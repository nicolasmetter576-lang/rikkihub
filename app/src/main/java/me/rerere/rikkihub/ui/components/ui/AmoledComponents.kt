package me.rerere.rikkihub.ui.components.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonShapes
import androidx.compose.material3.IconButtonColors
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.IconButtonShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.SheetState
import androidx.compose.material3.Surface
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import me.rerere.rikkihub.ui.theme.LocalAmoledStrong
import me.rerere.rikkihub.ui.theme.LocalDarkMode
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.theme.amoledOutline
import me.rerere.rikkihub.ui.theme.amoledOutlineBorder
import me.rerere.rikkihub.ui.theme.finish
import me.rerere.rikkihub.utils.getActivity

// 与 Material3 保持一致的调用约定。强劲 AMOLED 下，黑底浮层与无底色按键都保留轮廓。
@Composable
fun AlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: @Composable (() -> Unit)? = null,
    icon: @Composable (() -> Unit)? = null,
    title: @Composable (() -> Unit)? = null,
    text: @Composable (() -> Unit)? = null,
    properties: DialogProperties = DialogProperties(),
) {
    val face = LocalFinishes.current
    val shape = RoundedCornerShape(14.dp)
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = confirmButton,
        modifier = modifier.finish(face.group, shape, face.grain, face.rim, face.light).amoledOutline(shape),
        dismissButton = dismissButton,
        icon = icon,
        title = title?.let { heading ->
            { ProvideTextStyle(MaterialTheme.typography.titleMediumEmphasized, heading) }
        },
        text = text,
        shape = shape,
        containerColor = if (face.control == null) face.paper else Color.Transparent,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        properties = properties,
    )
}

private val CompactSheetShape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)

@Composable
private fun CompactSheetDragHandle() {
    Box(
        modifier = Modifier
            .semantics { contentDescription = "Drag handle" }
            .padding(top = 8.dp, bottom = 6.dp)
            .size(width = 40.dp, height = 4.dp)
            .keySurface(MaterialTheme.colorScheme.onSurface.copy(alpha = .28f), CircleShape, pressed = true),
    )
}

@Composable
fun ModalBottomSheet(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    sheetState: SheetState = rememberModalBottomSheetState(),
    sheetGesturesEnabled: Boolean = true,
    dragHandle: @Composable (() -> Unit)? = { CompactSheetDragHandle() },
    contentWindowInsets: @Composable () -> WindowInsets = { BottomSheetDefaults.modalWindowInsets },
    content: @Composable ColumnScope.() -> Unit,
) {
    val outline = amoledOutlineBorder()
    val face = LocalFinishes.current
    val shape = CompactSheetShape
    val view = LocalView.current
    val host = (view.parent as? DialogWindowProvider)?.window ?: view.context.getActivity()?.window
    val lightSheet = face.paper.luminance() > .5f
    val lightStatusBar = host?.let { WindowCompat.getInsetsController(it, view).isAppearanceLightStatusBars }
        ?: lightSheet
    // 半屏时状态栏背后仍是原页面。面板上沿越过图标中心后，才按面板底色切换。
    val statusHeight = WindowInsets.statusBars.getTop(LocalDensity.current)
    val coversStatusBar by remember(sheetState, statusHeight) {
        derivedStateOf { sheetState.hasExpandedState && sheetState.requireOffset() < statusHeight / 2f }
    }
    androidx.compose.material3.ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        // 物理面板随系统拖动和键盘偏移，只在面板内部绘制上沿。
        modifier = if (outline == null && face.control == null) modifier else modifier.drawWithCache {
            val panel = shape.createOutline(size, layoutDirection, this)
            val glint = Brush.verticalGradient(
                0f to face.light,
                .15f to Color.Transparent,
                1f to Color.Transparent,
                endY = 12.dp.toPx(),
            )
            onDrawWithContent {
                drawContent()
                val top = runCatching { sheetState.requireOffset() }.getOrNull() ?: return@onDrawWithContent
                translate(top = top) {
                    if (face.control != null) {
                        drawOutline(panel, brush = glint)
                        drawOutline(panel, face.rim, style = Stroke(1.dp.toPx()))
                    }
                    if (outline != null) drawOutline(panel, brush = outline.brush, style = Stroke(outline.width.toPx()))
                }
            }
        },
        sheetState = sheetState,
        sheetGesturesEnabled = sheetGesturesEnabled,
        shape = shape,
        containerColor = face.paper,
        contentColor = MaterialTheme.colorScheme.onSurface,
        dragHandle = dragHandle,
        contentWindowInsets = contentWindowInsets,
        properties = ModalBottomSheetProperties(
            isAppearanceLightStatusBars = if (coversStatusBar) lightSheet else lightStatusBar,
            isAppearanceLightNavigationBars = lightSheet,
        ),
        content = content,
    )
}

@Composable
fun DropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    offset: DpOffset = DpOffset(0.dp, 0.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    val face = LocalFinishes.current
    val shape = MaterialTheme.shapes.medium
    androidx.compose.material3.DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = modifier.finish(face.group, shape, face.grain, light = face.light),
        offset = offset,
        shape = shape,
        containerColor = face.paper,
        shadowElevation = if (face.control == null) 0.dp else 4.dp,
        border = amoledOutlineBorder() ?: BorderStroke(.7.dp, MaterialTheme.colorScheme.outlineVariant),
        content = content,
    )
}

@Composable
internal fun Modifier.keySurface(
    color: Color,
    shape: Shape,
    pressed: Boolean,
    surface: Brush? = null,
): Modifier {
    val face = LocalFinishes.current
    val blank = LocalAmoledStrong.current && color == Color.Black
    val base = if (blank) SolidColor(Color.Black) else surface ?: face.key(color)
    if (face.control == null) return clip(shape).background(base).then(if (blank) Modifier.amoledOutline(shape) else Modifier)
    val dark = LocalDarkMode.current
    return clip(shape).drawWithCache {
        val lip = (if (pressed) .35.dp else 1.55.dp).toPx()
        val top = Size(size.width, (size.height - lip).coerceAtLeast(0f))
        val outline = shape.createOutline(top, layoutDirection, this)
        val bevel = Brush.verticalGradient(
            0f to if (pressed) Color.Black.copy(alpha = .4f) else face.light,
            .35f to Color.Transparent,
            .84f to Color.Black.copy(alpha = .12f),
            1f to if (pressed) face.light else Color.Black.copy(alpha = .34f),
        )
        val edge = Stroke(1.5.dp.toPx())
        val shade = if (dark) .52f else .36f
        val side = lerp(color, Color.Black, shade)
        val well = Brush.verticalGradient(
            0f to Color.Black.copy(alpha = .23f),
            .22f to Color.Black.copy(alpha = .1f),
            1f to Color.Transparent,
        )
        onDrawBehind {
            drawRect(if (blank) Color.Black else side)
            drawOutline(outline, base)
            if (pressed) drawOutline(outline, well)
            drawOutline(outline, bevel, style = edge)
            drawOutline(outline, face.rim, style = Stroke(.7.dp.toPx()))
        }
    }
}

@Composable
private fun ControlButton(
    onClick: () -> Unit,
    modifier: Modifier,
    enabled: Boolean,
    shape: Shape,
    colors: ButtonColors,
    contentPadding: PaddingValues,
    pressedShape: Shape = shape,
    surface: Brush? = null,
    border: BorderStroke? = null,
    minWidth: Dp = ButtonDefaults.MinWidth,
    content: @Composable RowScope.() -> Unit,
) {
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    val outline = if (pressed) pressedShape else shape
    val background = if (enabled) colors.containerColor else colors.disabledContainerColor
    val fill = if (enabled && (background.alpha > 0f || surface != null)) {
        Modifier.keySurface(background, outline, pressed, surface)
    } else {
        Modifier.background(background, outline)
    }
    Surface(
        onClick = onClick,
        modifier = modifier.semantics { role = Role.Button },
        enabled = enabled,
        shape = outline,
        color = Color.Transparent,
        contentColor = if (enabled) colors.contentColor else colors.disabledContentColor,
        border = border ?: if (background.alpha == 0f) amoledOutlineBorder() else null,
        interactionSource = interactions,
    ) {
        ProvideTextStyle(MaterialTheme.typography.labelLarge) {
            Row(
                modifier = Modifier
                    .defaultMinSize(minWidth = minWidth, minHeight = ButtonDefaults.MinHeight)
                    .then(fill)
                    .padding(contentPadding),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
                content = content,
            )
        }
    }
}

@Composable
fun Button(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = MaterialTheme.shapes.small,
    colors: ButtonColors = ButtonDefaults.buttonColors(
        containerColor = LocalFinishes.current.action,
        contentColor = LocalFinishes.current.actionInk,
    ),
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
    content: @Composable RowScope.() -> Unit,
) = ControlButton(onClick, modifier, enabled, shape, colors, contentPadding, content = content)

@Composable
internal fun OutlinedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = MaterialTheme.shapes.small,
    colors: ButtonColors = ButtonDefaults.outlinedButtonColors(),
    contentPadding: PaddingValues = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
    content: @Composable RowScope.() -> Unit,
) {
    val neutral = LocalFinishes.current.control.takeIf { colors.containerColor.alpha == 0f }
    val ink = if (neutral != null && colors.contentColor == MaterialTheme.colorScheme.primary) {
        MaterialTheme.colorScheme.onSurface
    } else colors.contentColor
    val border = if (neutral == null) ButtonDefaults.outlinedButtonBorder(enabled) else amoledOutlineBorder()
    val fill = if (neutral == null) colors.containerColor else MaterialTheme.colorScheme.surfaceContainerHigh
    ControlButton(
        onClick, modifier, enabled, shape, colors.copy(containerColor = fill, contentColor = ink), contentPadding,
        surface = neutral, border = border, content = content,
    )
}

@Composable
fun FilledTonalButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shapes: ButtonShapes? = null,
    colors: ButtonColors? = null,
    contentPadding: PaddingValues? = null,
    content: @Composable RowScope.() -> Unit,
) {
    val resolved = colors ?: if (LocalAmoledStrong.current) ButtonDefaults.outlinedButtonColors()
        else ButtonDefaults.filledTonalButtonColors()
    val shape = shapes?.shape ?: MaterialTheme.shapes.small
    ControlButton(
        onClick, modifier, enabled, shape, resolved, contentPadding ?: PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        pressedShape = shapes?.pressedShape ?: shape, border = amoledOutlineBorder(), content = content,
    )
}

@Composable
fun FilledTonalIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shapes: IconButtonShapes? = null,
    colors: IconButtonColors? = null,
    content: @Composable () -> Unit,
) {
    val resolved = colors ?: if (LocalAmoledStrong.current) {
        IconButtonDefaults.filledTonalIconButtonColors(
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        )
    } else IconButtonDefaults.filledTonalIconButtonColors()
    val shape = shapes?.shape ?: MaterialTheme.shapes.small
    ControlButton(
        onClick, modifier, enabled, shape,
        colors = ButtonDefaults.buttonColors(
            containerColor = resolved.containerColor,
            contentColor = resolved.contentColor,
            disabledContainerColor = resolved.disabledContainerColor,
            disabledContentColor = resolved.disabledContentColor,
        ),
        contentPadding = PaddingValues(0.dp),
        pressedShape = shapes?.pressedShape ?: shape,
        border = amoledOutlineBorder(),
        minWidth = ButtonDefaults.MinHeight,
    ) { content() }
}
