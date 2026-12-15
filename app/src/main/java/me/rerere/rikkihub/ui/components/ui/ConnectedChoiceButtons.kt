package me.rerere.rikkihub.ui.components.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.ui.draw.alpha
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Tick02
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastForEachIndexed
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.LocalDesign
import me.rerere.rikkihub.ui.theme.LocalFinishes

// 连接式单选按钮组，选中项更宽；选项不多（两到四个）时用来代替下拉框
@Composable
fun <T> ConnectedChoiceButtons(
    options: List<T>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    // 未选中按钮的底色，要和所在容器的底色拉开
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
    minHeight: Dp = 48.dp,
    content: @Composable (option: T, selected: Boolean) -> Unit,
) {
    ConnectedButtons(
        options = options,
        isSelected = { it == selected },
        onClick = { option, isSelected -> if (!isSelected) onSelect(option) },
        role = Role.RadioButton,
        growSelected = true,
        modifier = modifier.selectableGroup(),
        containerColor = containerColor,
        minHeight = minHeight,
        content = content,
    )
}

// 连接式多选按钮组，每个按钮各自开关
@Composable
fun <T> ConnectedMultiChoiceButtons(
    options: List<T>,
    selected: Collection<T>,
    onToggle: (option: T, checked: Boolean) -> Unit,
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
    minHeight: Dp = 48.dp,
    content: @Composable (option: T, selected: Boolean) -> Unit,
) {
    ConnectedButtons(
        options = options,
        isSelected = { it in selected },
        onClick = { option, isSelected -> onToggle(option, !isSelected) },
        role = Role.Checkbox,
        // 多选时可能同时选中好几个，都变宽没有意义
        growSelected = false,
        modifier = modifier,
        containerColor = containerColor,
        minHeight = minHeight,
        content = content,
    )
}

@Composable
private fun <T> ConnectedButtons(
    options: List<T>,
    isSelected: (T) -> Boolean,
    onClick: (option: T, isSelected: Boolean) -> Unit,
    role: Role,
    growSelected: Boolean,
    modifier: Modifier,
    containerColor: Color,
    minHeight: Dp,
    content: @Composable (option: T, selected: Boolean) -> Unit,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
    ) {
        options.fastForEachIndexed { index, option ->
            val selected = isSelected(option)
            val weight by animateFloatAsState(
                targetValue = if (selected && growSelected) 1.3f else 1f,
                animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
            )
            ChoiceButton(
                selected = selected,
                onClick = { onClick(option, selected) },
                modifier = Modifier.weight(weight),
                shape = segmentShape(index, options.size),
                role = role,
                containerColor = containerColor,
                height = minHeight,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            ) {
                content(option, selected)
            }
        }
    }
}

@Composable
internal fun ChoiceButton(
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier,
    role: Role,
    containerColor: Color,
    shape: Shape = MaterialTheme.shapes.small,
    height: Dp = 36.dp,
    contentPadding: PaddingValues = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val colors = MaterialTheme.colorScheme
    val face = LocalFinishes.current
    val interaction = if (role == Role.Checkbox) {
        Modifier.toggleable(selected, enabled = enabled, role = role, interactionSource = source, onValueChange = { onClick() })
    } else {
        Modifier.selectable(selected, enabled = enabled, role = role, interactionSource = source, onClick = onClick)
    }
    Row(
        modifier = modifier.minimumInteractiveComponentSize()
            .heightIn(min = height)
            .alpha(if (enabled) 1f else .46f)
            .keySurface(
                if (selected) face.action else containerColor,
                shape,
                pressed = pressed || (selected && role == Role.Checkbox),
                surface = face.control.takeIf { !selected && containerColor == colors.surfaceContainerHigh },
            )
            .selectionEdge(selected, shape)
            .then(interaction)
            .padding(contentPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        CompositionLocalProvider(LocalContentColor provides if (selected) face.actionInk else colors.onSurface) {
            ProvideTextStyle(MaterialTheme.typography.labelLarge, content)
        }
    }
}

@Composable
internal fun segmentShape(index: Int, count: Int): Shape {
    val outer = LocalDesign.current.corner
    val start = if (index == 0) outer else 3.dp
    val end = if (index == count - 1) outer else 3.dp
    return RoundedCornerShape(start, end, end, start)
}

@Composable
internal fun SingleChoiceSegmentedButtonRow(
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier = modifier.selectableGroup().height(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        content = content,
    )
}

@Composable
internal fun MultiChoiceSegmentedButtonRow(
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier = modifier.height(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        content = content,
    )
}

@Composable
internal fun RowScope.SegmentedButton(
    selected: Boolean,
    onClick: () -> Unit,
    shape: Shape,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentPadding: PaddingValues = PaddingValues(horizontal = 6.dp, vertical = 5.dp),
    icon: @Composable () -> Unit = { Icon(HugeIcons.Tick02, null, Modifier.size(15.dp)) },
    label: @Composable () -> Unit,
) {
    ChoiceButton(
        selected = selected,
        onClick = onClick,
        modifier = modifier.weight(1f).fillMaxHeight(),
        role = Role.RadioButton,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = shape,
        enabled = enabled,
        contentPadding = contentPadding,
    ) {
        if (selected) icon()
        label()
    }
}

@Composable
internal fun RowScope.SegmentedButton(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    shape: Shape,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    label: @Composable () -> Unit,
) {
    ChoiceButton(
        selected = checked,
        onClick = { onCheckedChange(!checked) },
        modifier = modifier.weight(1f).fillMaxHeight(),
        role = Role.Checkbox,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = shape,
        enabled = enabled,
        contentPadding = PaddingValues(horizontal = 5.dp, vertical = 5.dp),
    ) {
        if (checked) Icon(HugeIcons.Tick02, null, Modifier.size(15.dp))
        label()
    }
}

// 按钮组里的一行文字，选中时前面带图标
@Composable
fun ConnectedChoiceLabel(
    text: String,
    selected: Boolean,
    icon: ImageVector? = null,
) {
    if (icon != null) {
        AnimatedVisibility(
            visible = selected,
            enter = expandHorizontally(MaterialTheme.motionScheme.fastSpatialSpec()) + fadeIn(),
            exit = shrinkHorizontally(MaterialTheme.motionScheme.fastSpatialSpec()) + fadeOut(),
        ) {
            Row {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(ToggleButtonDefaults.IconSize),
                )
                Spacer(Modifier.width(ToggleButtonDefaults.IconSpacing))
            }
        }
    }
    Text(
        text = text,
        // 几个按钮并排时较长的译文放不下，自动缩小字号
        autoSize = TextAutoSize.StepBased(minFontSize = 11.sp, maxFontSize = 14.sp),
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Ellipsis,
    )
}
