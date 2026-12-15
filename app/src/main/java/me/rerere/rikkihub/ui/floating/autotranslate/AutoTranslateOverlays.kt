package me.rerere.rikkihub.ui.floating.autotranslate

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuToolbarProvider
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import me.rerere.rikkihub.ui.components.ui.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Fullscreen
import me.rerere.hugeicons.stroke.Layers01
import me.rerere.hugeicons.stroke.Pause
import me.rerere.hugeicons.stroke.Play
import me.rerere.hugeicons.stroke.TextSelection
import me.rerere.rikkihub.R
import me.rerere.rikkihub.service.autotranslate.AutoWatchUiState
import me.rerere.rikkihub.service.autotranslate.PauseReason
import me.rerere.rikkihub.service.autotranslate.RegionRect
import me.rerere.rikkihub.service.autotranslate.RenderedFrameSnapshot
import me.rerere.rikkihub.ui.floating.InlineTextContextMenu
import me.rerere.rikkihub.ui.floating.assistive.BallBounds
import me.rerere.rikkihub.ui.theme.amoledOutline
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

internal enum class AutoTranslateGuidanceKind {
    OVERLAY_PERMISSION_REQUIRED,
    ACCESSIBILITY_REQUIRED,
    OFFLINE_MODEL_MISSING,
    VISION_MODEL_UNSUPPORTED,
}

private enum class DragHandle {
    NEW_RECT,
    TOP_LEFT,
    TOP_RIGHT,
    BOTTOM_LEFT,
    BOTTOM_RIGHT,
}

@Composable
internal fun AutoTranslateRegionSelector(
    safeBoundsDp: BallBounds,
    initialRegionPx: RegionRect?,
    onConfirm: (RegionRect) -> Unit,
    onCancel: () -> Unit,
) {
    val view = LocalView.current
    val density = LocalDensity.current
    val minWidthPx = with(density) { 64.dp.toPx() }
    val minHeightPx = with(density) { 40.dp.toPx() }
    val handleHitPx = with(density) { 28.dp.toPx() }
    val primaryColor = MaterialTheme.colorScheme.primary

    var rectLeft by remember { mutableStateOf(0f) }
    var rectTop by remember { mutableStateOf(0f) }
    var rectRight by remember { mutableStateOf(0f) }
    var rectBottom by remember { mutableStateOf(0f) }
    var hasRect by remember { mutableStateOf(false) }

    // Restore previous region (in local view coords) if re-selecting
    remember(initialRegionPx) {
        if (initialRegionPx != null && !initialRegionPx.isEmpty) {
            val loc = IntArray(2)
            view.getLocationOnScreen(loc)
            rectLeft = (initialRegionPx.left - loc[0]).toFloat()
            rectTop = (initialRegionPx.top - loc[1]).toFloat()
            rectRight = (initialRegionPx.right - loc[0]).toFloat()
            rectBottom = (initialRegionPx.bottom - loc[1]).toFloat()
            hasRect = true
        }
        true
    }

    val isValid = hasRect && (rectRight - rectLeft) >= minWidthPx && (rectBottom - rectTop) >= minHeightPx

    Box(
        modifier = Modifier
            .fillMaxSize()
            .testTag("auto_translate_region_selector")
            .pointerInput(Unit) {
                var activeHandle = DragHandle.NEW_RECT
                var anchorX = 0f
                var anchorY = 0f
                detectDragGestures(
                    onDragStart = { start ->
                        if (hasRect) {
                            val corners = listOf(
                                DragHandle.TOP_LEFT to Offset(rectLeft, rectTop),
                                DragHandle.TOP_RIGHT to Offset(rectRight, rectTop),
                                DragHandle.BOTTOM_LEFT to Offset(rectLeft, rectBottom),
                                DragHandle.BOTTOM_RIGHT to Offset(rectRight, rectBottom),
                            )
                            val closest = corners.minByOrNull { hypot(start.x - it.second.x, start.y - it.second.y) }
                            if (closest != null && hypot(start.x - closest.second.x, start.y - closest.second.y) <= handleHitPx) {
                                activeHandle = closest.first
                                return@detectDragGestures
                            }
                        }
                        activeHandle = DragHandle.NEW_RECT
                        anchorX = start.x.coerceIn(0f, size.width.toFloat())
                        anchorY = start.y.coerceIn(0f, size.height.toFloat())
                        rectLeft = anchorX
                        rectTop = anchorY
                        rectRight = anchorX
                        rectBottom = anchorY
                        hasRect = true
                    },
                    onDrag = { change, _ ->
                        change.consume()
                        val px = change.position.x.coerceIn(0f, size.width.toFloat())
                        val py = change.position.y.coerceIn(0f, size.height.toFloat())
                        when (activeHandle) {
                            DragHandle.NEW_RECT -> {
                                rectLeft = minOf(anchorX, px)
                                rectRight = maxOf(anchorX, px)
                                rectTop = minOf(anchorY, py)
                                rectBottom = maxOf(anchorY, py)
                            }
                            DragHandle.TOP_LEFT -> {
                                rectLeft = minOf(px, rectRight - minWidthPx)
                                rectTop = minOf(py, rectBottom - minHeightPx)
                            }
                            DragHandle.TOP_RIGHT -> {
                                rectRight = maxOf(px, rectLeft + minWidthPx)
                                rectTop = minOf(py, rectBottom - minHeightPx)
                            }
                            DragHandle.BOTTOM_LEFT -> {
                                rectLeft = minOf(px, rectRight - minWidthPx)
                                rectBottom = maxOf(py, rectTop + minHeightPx)
                            }
                            DragHandle.BOTTOM_RIGHT -> {
                                rectRight = maxOf(px, rectLeft + minWidthPx)
                                rectBottom = maxOf(py, rectTop + minHeightPx)
                            }
                        }
                    },
                )
            },
    ) {
        // Scrim with transparent cutout over selected rectangle
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen),
        ) {
            drawRect(color = Color.Black.copy(alpha = 0.48f))
            if (hasRect && abs(rectRight - rectLeft) > 2f && abs(rectBottom - rectTop) > 2f) {
                val topLeft = Offset(rectLeft, rectTop)
                val rectSize = Size(rectRight - rectLeft, rectBottom - rectTop)
                drawRoundRect(
                    color = Color.Transparent,
                    topLeft = topLeft,
                    size = rectSize,
                    cornerRadius = CornerRadius(6.dp.toPx()),
                    blendMode = BlendMode.Clear,
                )
                drawRoundRect(
                    color = primaryColor,
                    topLeft = topLeft,
                    size = rectSize,
                    cornerRadius = CornerRadius(6.dp.toPx()),
                    style = Stroke(width = 2.dp.toPx()),
                )
                val handleR = 6.dp.toPx()
                val handles = listOf(
                    Offset(rectLeft, rectTop),
                    Offset(rectRight, rectTop),
                    Offset(rectLeft, rectBottom),
                    Offset(rectRight, rectBottom),
                )
                for (pt in handles) {
                    drawCircle(color = Color.White, radius = handleR, center = pt)
                    drawCircle(color = primaryColor, radius = handleR - 2.dp.toPx(), center = pt)
                }
            }
        }

        // Top instruction pill safely inside top cutout/status bar
        Surface(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = (safeBoundsDp.top + 12f).dp, start = 16.dp, end = 16.dp),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f),
            shadowElevation = 4.dp,
        ) {
            Text(
                text = stringResource(R.string.auto_translate_select_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            )
        }

        // Bottom confirm/cancel bar above navigation bar
        val bottomPad = with(density) {
            val viewH = view.height.takeIf { it > 0 }?.toDp()?.value ?: safeBoundsDp.bottom
            (viewH - safeBoundsDp.bottom + 16f).coerceAtLeast(16f).dp
        }
        Surface(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = bottomPad, start = 16.dp, end = 16.dp),
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.96f),
            shadowElevation = 6.dp,
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedButton(
                    onClick = onCancel,
                    modifier = Modifier.testTag("auto_translate_select_cancel"),
                ) {
                    Text(stringResource(R.string.cancel))
                }
                Button(
                    enabled = isValid,
                    onClick = {
                        val loc = IntArray(2)
                        view.getLocationOnScreen(loc)
                        val screenRect = RegionRect(
                            left = loc[0] + rectLeft.roundToInt(),
                            top = loc[1] + rectTop.roundToInt(),
                            right = loc[0] + rectRight.roundToInt(),
                            bottom = loc[1] + rectBottom.roundToInt(),
                        )
                        onConfirm(screenRect)
                    },
                    modifier = Modifier.testTag("auto_translate_select_confirm"),
                ) {
                    Text(stringResource(R.string.auto_translate_select_confirm))
                }
            }
        }
    }
}

@Composable
internal fun AutoTranslateMiniControlBar(
    state: AutoWatchUiState,
    onTogglePause: () -> Unit,
    onReselect: () -> Unit,
    onToggleDisplayMode: () -> Unit,
    onExpandFullText: () -> Unit,
    onStop: () -> Unit,
    onDragBy: (dx: Float, dy: Float) -> Unit,
) {
    val shape = RoundedCornerShape(20.dp)
    val statusColor = when {
        state.errorHint != null -> MaterialTheme.colorScheme.error
        state.isPaused -> Color(0xFFF59E0B)
        else -> Color(0xFF22C55E)
    }

    val pauseLabel = remember(state.pauseReasons, state.errorHint) {
        when {
            state.errorHint != null -> state.errorHint
            PauseReason.ROTATION in state.pauseReasons -> null // mapped below via stringResource
            else -> null
        }
    }
    val statusText: String? = when {
        pauseLabel != null -> pauseLabel
        PauseReason.ROTATION in state.pauseReasons -> stringResource(R.string.auto_translate_paused_rotation)
        PauseReason.GEOMETRY_UNVERIFIED in state.pauseReasons -> stringResource(R.string.auto_translate_paused_geometry)
        PauseReason.CLEAN_FRAME_FAILED in state.pauseReasons -> stringResource(R.string.auto_translate_paused_clean_frame)
        PauseReason.OCCLUDED in state.pauseReasons -> stringResource(R.string.auto_translate_paused_occluded)
        PauseReason.WINDOW_LOST in state.pauseReasons -> stringResource(R.string.auto_translate_paused_window_lost)
        PauseReason.SCREEN_OFF in state.pauseReasons -> stringResource(R.string.auto_translate_paused_generic)
        PauseReason.USER in state.pauseReasons -> stringResource(R.string.auto_translate_paused_generic)
        state.isPaused -> stringResource(R.string.auto_translate_paused_generic)
        else -> null
    }

    Surface(
        modifier = Modifier
            .amoledOutline(shape)
            .testTag("auto_translate_control_bar")
            .pointerInput(Unit) {
                detectDragGestures { change, dragAmount ->
                    change.consume()
                    onDragBy(dragAmount.x, dragAmount.y)
                }
            },
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f),
        shadowElevation = 6.dp,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                // Status dot / spinner
                Box(
                    modifier = Modifier
                        .padding(horizontal = 4.dp)
                        .size(16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    if (state.isProcessing && !state.isPaused) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(12.dp),
                            strokeWidth = 1.6.dp,
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .background(statusColor, CircleShape),
                        )
                    }
                }

                // Pause / Resume
                IconButton(
                    onClick = onTogglePause,
                    modifier = Modifier
                        .size(32.dp)
                        .testTag("auto_translate_bar_pause"),
                ) {
                    Icon(
                        imageVector = if (state.isPaused) HugeIcons.Play else HugeIcons.Pause,
                        contentDescription = stringResource(
                            if (state.isPaused) R.string.auto_translate_resume else R.string.auto_translate_pause,
                        ),
                        modifier = Modifier.size(16.dp),
                    )
                }

                // Re-select region
                IconButton(
                    onClick = onReselect,
                    modifier = Modifier
                        .size(32.dp)
                        .testTag("auto_translate_bar_reselect"),
                ) {
                    Icon(
                        imageVector = HugeIcons.TextSelection,
                        contentDescription = stringResource(R.string.auto_translate_reselect),
                        modifier = Modifier.size(16.dp),
                    )
                }

                // Toggle Whole-Region / Per-Block display
                IconButton(
                    onClick = onToggleDisplayMode,
                    modifier = Modifier
                        .size(32.dp)
                        .testTag("auto_translate_bar_mode"),
                ) {
                    Icon(
                        imageVector = HugeIcons.Layers01,
                        contentDescription = stringResource(R.string.auto_translate_toggle_mode),
                        tint = if (state.effectiveWholeRegion) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                        modifier = Modifier.size(16.dp),
                    )
                }

                // Expand Full Text
                IconButton(
                    onClick = onExpandFullText,
                    modifier = Modifier
                        .size(32.dp)
                        .testTag("auto_translate_bar_fulltext"),
                ) {
                    Icon(
                        imageVector = HugeIcons.Fullscreen,
                        contentDescription = stringResource(R.string.auto_translate_full_text),
                        modifier = Modifier.size(16.dp),
                    )
                }

                // Close / Stop
                IconButton(
                    onClick = onStop,
                    modifier = Modifier
                        .size(32.dp)
                        .testTag("auto_translate_bar_close"),
                ) {
                    Icon(
                        imageVector = HugeIcons.Cancel01,
                        contentDescription = stringResource(R.string.auto_translate_stop),
                        modifier = Modifier.size(16.dp),
                    )
                }
            }

            if (!statusText.isNullOrBlank()) {
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (state.errorHint != null) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .widthIn(max = 220.dp)
                        .padding(horizontal = 6.dp, vertical = 1.dp)
                        .testTag("auto_translate_bar_status"),
                )
            }
        }
    }
}

@Composable
internal fun AutoTranslateFullTextPanel(
    snapshot: RenderedFrameSnapshot?,
    bounds: BallBounds,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val width = minOf(460f, bounds.width)
    val shape = MaterialTheme.shapes.large
    val copiedToast = stringResource(R.string.copied)

    fun copyText(text: String) {
        if (text.isBlank()) return
        val cm = context.getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText("auto_translate", text))
        Toast.makeText(context, copiedToast, Toast.LENGTH_SHORT).show()
    }

    Surface(
        modifier = Modifier
            .padding(top = bounds.top.dp)
            .width(width.dp)
            .heightIn(max = minOf(520f, bounds.height).dp)
            .amoledOutline(shape)
            .testTag("auto_translate_fulltext_panel"),
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shadowElevation = 8.dp,
        onClick = {},
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.auto_translate_full_text),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                val fullJoined = snapshot?.wholeRegionText.orEmpty()
                if (fullJoined.isNotBlank()) {
                    IconButton(
                        onClick = { copyText(fullJoined) },
                        modifier = Modifier
                            .size(32.dp)
                            .testTag("auto_translate_fulltext_copy_all"),
                    ) {
                        Icon(HugeIcons.Copy01, stringResource(R.string.copy), Modifier.size(16.dp))
                    }
                }
                IconButton(
                    onClick = onClose,
                    modifier = Modifier
                        .size(32.dp)
                        .testTag("auto_translate_fulltext_close"),
                ) {
                    Icon(HugeIcons.Cancel01, stringResource(R.string.assistive_close), Modifier.size(16.dp))
                }
            }

            HorizontalDivider()

            val blocks = snapshot?.blocks.orEmpty()
            val textMenu = remember { InlineTextContextMenu() }
            if (blocks.isEmpty() && snapshot?.wholeRegionText.isNullOrBlank()) {
                Text(
                    text = stringResource(R.string.auto_translate_full_text_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 12.dp),
                )
            } else {
                textMenu.Bar()
                CompositionLocalProvider(LocalTextContextMenuToolbarProvider provides textMenu) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (blocks.isNotEmpty()) {
                            blocks.forEachIndexed { idx, block ->
                                SelectionContainer {
                                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        if (block.sourceText.isNotBlank()) {
                                            Text(
                                                text = block.sourceText,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        Text(
                                            text = block.translatedText,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                    }
                                }
                                if (idx < blocks.lastIndex) {
                                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                                }
                            }
                        } else {
                            SelectionContainer {
                                Text(
                                    text = snapshot?.wholeRegionText.orEmpty(),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun AutoTranslateGuidanceDialog(
    kind: AutoTranslateGuidanceKind,
    bounds: BallBounds,
    onPrimaryAction: () -> Unit,
    onSecondaryAction: (() -> Unit)?,
    onCancel: () -> Unit,
) {
    val width = minOf(360f, bounds.width)
    val shape = MaterialTheme.shapes.large
    val titleRes = when (kind) {
        AutoTranslateGuidanceKind.OVERLAY_PERMISSION_REQUIRED -> R.string.auto_translate_overlay_required_title
        AutoTranslateGuidanceKind.ACCESSIBILITY_REQUIRED -> R.string.auto_translate_a11y_required_title
        AutoTranslateGuidanceKind.OFFLINE_MODEL_MISSING -> R.string.screenshot_translate_offline_title
        AutoTranslateGuidanceKind.VISION_MODEL_UNSUPPORTED -> R.string.screenshot_translate_vision_model
    }
    val bodyRes = when (kind) {
        AutoTranslateGuidanceKind.OVERLAY_PERMISSION_REQUIRED -> R.string.auto_translate_overlay_required_body
        AutoTranslateGuidanceKind.ACCESSIBILITY_REQUIRED -> R.string.auto_translate_a11y_required_body
        AutoTranslateGuidanceKind.OFFLINE_MODEL_MISSING -> R.string.screenshot_translate_offline_missing_hint
        AutoTranslateGuidanceKind.VISION_MODEL_UNSUPPORTED -> R.string.screenshot_translate_vision_unsupported
    }
    val primaryRes = when (kind) {
        AutoTranslateGuidanceKind.OVERLAY_PERMISSION_REQUIRED -> R.string.auto_translate_open_overlay_settings
        AutoTranslateGuidanceKind.ACCESSIBILITY_REQUIRED -> R.string.screenshot_translate_capture_open_a11y
        AutoTranslateGuidanceKind.OFFLINE_MODEL_MISSING -> R.string.screenshot_translate_go_download
        AutoTranslateGuidanceKind.VISION_MODEL_UNSUPPORTED -> R.string.screenshot_translate_open_settings
    }
    val secondaryRes = when (kind) {
        AutoTranslateGuidanceKind.OFFLINE_MODEL_MISSING -> R.string.screenshot_translate_switch_vision
        AutoTranslateGuidanceKind.VISION_MODEL_UNSUPPORTED -> R.string.screenshot_translate_switch_offline
        else -> null
    }

    Surface(
        modifier = Modifier
            .padding(top = bounds.top.dp)
            .width(width.dp)
            .amoledOutline(shape)
            .testTag("auto_translate_guidance_dialog"),
        shape = shape,
        shadowElevation = 8.dp,
        onClick = {},
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(titleRes),
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                text = stringResource(bodyRes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = onCancel,
                    modifier = Modifier.testTag("auto_translate_guidance_cancel"),
                ) {
                    Text(stringResource(R.string.cancel))
                }
                if (secondaryRes != null && onSecondaryAction != null) {
                    Spacer(Modifier.width(4.dp))
                    TextButton(
                        onClick = onSecondaryAction,
                        modifier = Modifier.testTag("auto_translate_guidance_secondary"),
                    ) {
                        Text(stringResource(secondaryRes))
                    }
                }
                Spacer(Modifier.width(4.dp))
                TextButton(
                    onClick = onPrimaryAction,
                    modifier = Modifier.testTag("auto_translate_guidance_primary"),
                ) {
                    Text(stringResource(primaryRes))
                }
            }
        }
    }
}
