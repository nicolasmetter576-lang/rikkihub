package me.rerere.rikkihub.ui.components.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.SelectableChipColors
import androidx.compose.material3.SliderColors
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SliderState
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Tick02
import me.rerere.rikkihub.ui.theme.AppIcon
import me.rerere.rikkihub.ui.theme.LocalAmoledStrong
import me.rerere.rikkihub.ui.theme.LocalDarkMode
import me.rerere.rikkihub.ui.theme.LocalFinishes

@Composable
internal fun Modifier.selectionEdge(selected: Boolean, shape: Shape): Modifier {
    val face = LocalFinishes.current
    if (!selected || face.control == null || !LocalDarkMode.current) return this
    val edge = lerp(face.actionInk, MaterialTheme.colorScheme.primary, .42f)
    return border(1.dp, edge.copy(alpha = .68f), shape)
}

@Composable
internal fun AssistChip(
    onClick: () -> Unit,
    label: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.heightIn(min = 32.dp),
        enabled = enabled,
        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
    ) {
        if (leadingIcon != null) {
            leadingIcon()
            Spacer(Modifier.width(5.dp))
        }
        if (trailingIcon == null) {
            label()
        } else {
            Box(Modifier.weight(1f, fill = false)) { label() }
            Spacer(Modifier.width(5.dp))
            trailingIcon()
        }
    }
}

@Composable
internal fun FilterChip(
    selected: Boolean,
    onClick: () -> Unit,
    label: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    shape: Shape = MaterialTheme.shapes.small,
    colors: SelectableChipColors? = null,
    border: BorderStroke? = null,
) {
    val face = LocalFinishes.current
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val fill = if (selected) colors?.selectedContainerColor ?: face.action
    else colors?.containerColor ?: MaterialTheme.colorScheme.surfaceContainerHigh
    val ink = if (selected) colors?.selectedLabelColor ?: face.actionInk
    else colors?.labelColor ?: MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier = modifier.minimumInteractiveComponentSize()
            .heightIn(min = 32.dp)
            .alpha(if (enabled) 1f else .45f)
            .keySurface(fill, shape, pressed, face.control.takeIf { !selected && colors == null })
            .then(if (border != null) Modifier.border(border, shape) else Modifier.selectionEdge(selected && colors == null, shape))
            .toggleable(selected, enabled, Role.Checkbox, source) { onClick() }
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        CompositionLocalProvider(LocalContentColor provides ink) {
            leadingIcon?.invoke()
            ProvideTextStyle(MaterialTheme.typography.labelLarge, label)
            trailingIcon?.invoke()
        }
    }
}

@Composable
internal fun Checkbox(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val face = LocalFinishes.current
    val shape = RoundedCornerShape(4.dp)
    val input = if (onCheckedChange != null) {
        Modifier.minimumInteractiveComponentSize().toggleable(checked, enabled, Role.Checkbox, onValueChange = onCheckedChange)
    } else Modifier
    Box(
        modifier.then(input).padding(2.dp).size(20.dp)
            .alpha(if (enabled) 1f else .42f)
            .then(if (checked) Modifier.keySurface(face.action, shape, false) else Modifier.inputSurface(shape)),
        contentAlignment = Alignment.Center,
    ) {
        if (checked) AppIcon(HugeIcons.Tick02, null, Modifier.size(16.dp), tint = face.actionInk)
    }
}

@Composable
internal fun RadioButton(
    selected: Boolean,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val input = if (onClick != null) {
        Modifier.minimumInteractiveComponentSize().selectable(selected, enabled, Role.RadioButton, onClick = onClick)
    } else Modifier
    Box(
        modifier.then(input).padding(2.dp).size(20.dp)
            .alpha(if (enabled) 1f else .42f)
            .inputSurface(CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) Box(Modifier.size(12.dp).keySurface(MaterialTheme.colorScheme.primary, CircleShape, false))
    }
}

@Composable
internal fun Slider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 0,
    onValueChangeFinished: (() -> Unit)? = null,
    colors: SliderColors = SliderDefaults.colors(),
) {
    val state = remember(steps, valueRange) {
        SliderState(value = value, steps = steps, trackRange = valueRange)
    }
    state.value = value
    val face = LocalFinishes.current
    val source = remember { MutableInteractionSource() }
    val thumb = when {
        face.control == null || LocalAmoledStrong.current -> null
        LocalDarkMode.current -> remember {
            Brush.verticalGradient(
                0f to Color(0xFFD4DBD8), .34f to Color(0xFFB8C4C3),
                .8f to Color(0xFF8F9A9C), 1f to Color(0xFF798788),
            )
        }
        else -> face.control
    }
    val dragged by source.collectIsDraggedAsState()
    val pressed by source.collectIsPressedAsState()
    androidx.compose.material3.Slider(
        state = state,
        onValueChange = onValueChange,
        onValueChangeFinished = onValueChangeFinished,
        modifier = modifier,
        enabled = enabled,
        interactionSource = source,
        colors = colors,
        thumb = {
            Box(
                Modifier.size(20.dp)
                    .alpha(if (enabled || thumb == null) 1f else .45f)
                    .keySurface(
                        if (enabled) colors.thumbColor else colors.disabledThumbColor,
                        RoundedCornerShape(5.dp),
                        dragged || pressed,
                        thumb,
                    ),
            )
        },
        track = { position ->
            val active = if (enabled) colors.activeTrackColor else colors.disabledActiveTrackColor
            val inactive = if (enabled) colors.inactiveTrackColor else colors.disabledInactiveTrackColor
            Box(Modifier.fillMaxWidth().height(5.dp).keySurface(inactive, CircleShape, true)) {
                Box(Modifier.fillMaxWidth(position.coercedValueAsFraction).height(5.dp).background(active, CircleShape))
                if (steps in 1..20) Box(Modifier.matchParentSize().drawBehind {
                    for (index in 1..steps) {
                        val x = index * size.width / (steps + 1)
                        drawCircle(Color.Black.copy(alpha = .24f), 1.dp.toPx(), Offset(x, size.height / 2))
                    }
                })
            }
        },
    )
}
