package me.rerere.rikkihub.ui.components.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import me.rerere.rikkihub.ui.theme.AppCompactTopBarHeight
import me.rerere.rikkihub.ui.theme.AppIcon
import me.rerere.rikkihub.ui.theme.AppTopBarHeight
import me.rerere.rikkihub.ui.theme.LocalDesign
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.theme.composerSurface
import me.rerere.rikkihub.ui.theme.titleColors
import me.rerere.rikkihub.ui.theme.titleSurface

@Composable
internal fun AppTopBar(
    title: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    navigationIcon: @Composable () -> Unit = {},
    actions: @Composable RowScope.() -> Unit = {},
    subtitle: (@Composable () -> Unit)? = null,
    expandedHeight: Dp = if (subtitle == null) AppCompactTopBarHeight else AppTopBarHeight,
    scrollBehavior: TopAppBarScrollBehavior? = null,
) {
    val colors = titleColors()
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides AppCompactTopBarHeight) {
        TopAppBar(
            modifier = modifier.titleSurface(),
            title = {
                Column {
                    ProvideTextStyle(MaterialTheme.typography.titleMediumEmphasized, title)
                    if (subtitle != null) {
                        CompositionLocalProvider(LocalContentColor provides colors.titleContentColor.copy(alpha = .78f)) {
                            ProvideTextStyle(MaterialTheme.typography.labelMedium, subtitle)
                        }
                    }
                }
            },
            navigationIcon = navigationIcon,
            actions = actions,
            colors = colors,
            expandedHeight = expandedHeight,
            scrollBehavior = scrollBehavior,
        )
    }
}

@Composable
internal fun AppBarAction(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    val ink = LocalContentColor.current
    val face = LocalFinishes.current
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    TextButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        shape = MaterialTheme.shapes.small,
        colors = ButtonDefaults.textButtonColors(contentColor = ink, disabledContentColor = ink.copy(alpha = .45f)),
        contentPadding = PaddingValues(0.dp),
        interactionSource = source,
    ) {
        val key = if (face.control != null) Modifier.keySurface(face.action, RoundedCornerShape(5.dp), pressed)
            else Modifier
        Row(
            modifier = key.heightIn(min = 32.dp).padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            content = content,
        )
    }
}

@Composable
internal fun AppFloatingToolbar(
    expanded: Boolean,
    modifier: Modifier = Modifier,
    leadingContent: (@Composable RowScope.() -> Unit)? = null,
    content: @Composable RowScope.() -> Unit,
) {
    val face = LocalFinishes.current
    val shape = RoundedCornerShape(LocalDesign.current.corner + 4.dp)
    val rim = if (face.rim.alpha > 0f) face.rim else MaterialTheme.colorScheme.outlineVariant
    val lineHeight = with(LocalDensity.current) { MaterialTheme.typography.labelLarge.lineHeight.toDp() }
    HorizontalFloatingToolbar(
        expanded = expanded,
        modifier = modifier
            .heightIn(max = maxOf(56.dp, lineHeight + 24.dp))
            .shadow(3.dp, shape, clip = false)
            .composerSurface(shape)
            .border(.7.dp, rim, shape),
        shape = shape,
        colors = FloatingToolbarDefaults.standardFloatingToolbarColors(
            toolbarContainerColor = Color.Transparent,
            toolbarContentColor = MaterialTheme.colorScheme.onSurface,
        ),
        expandedShadowElevation = 0.dp,
        collapsedShadowElevation = 0.dp,
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
        leadingContent = leadingContent,
        content = content,
    )
}

@Composable
internal fun AppFloatingAction(
    expanded: Boolean,
    icon: ImageVector,
    label: String,
    collapsedLabel: String = label,
    onClick: () -> Unit,
) {
    Button(onClick = onClick) {
        AppIcon(icon, if (expanded) null else collapsedLabel, Modifier.size(20.dp))
        AnimatedVisibility(expanded) {
            Text(label, Modifier.padding(start = 6.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
