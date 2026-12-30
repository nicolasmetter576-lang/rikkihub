package me.rerere.rikkihub.ui.pages.extensions.workspace

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.foundation.shape.RoundedCornerShape
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.components.ui.keySurface
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import me.rerere.rikkihub.ui.components.ui.AppBarAction
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.ui.theme.TitleGlyph
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ButtonDefaults
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip

/**
 * Row height of the editor toolbar (and the preview's Undo/Redo row). [id] is what
 * `DisplaySetting.workspaceEditorToolbarSize` stores, so it must never change. STANDARD is the look
 * before sizes existed: a 40dp button in a 48dp touch row.
 */
internal enum class WorkspaceEditorToolbarSize(
    val id: String,
    @StringRes val label: Int,
    val rowHeight: Dp,
    val fontSize: TextUnit,
    val horizontalPadding: Dp,
    val minWidth: Dp,
) {
    STANDARD("standard", R.string.setting_workspace_editor_toolbar_size_standard, 48.dp, 14.sp, 12.dp, 58.dp),
    COMPACT("compact", R.string.setting_workspace_editor_toolbar_size_compact, 40.dp, 14.sp, 10.dp, 48.dp),
    MINI("mini", R.string.setting_workspace_editor_toolbar_size_mini, 32.dp, 13.sp, 8.dp, 40.dp);

    companion object {
        /** Unknown ids (a newer or damaged setting) read as the default, MINI. */
        fun of(id: String): WorkspaceEditorToolbarSize = entries.firstOrNull { it.id == id } ?: MINI
    }
}

/**
 * A text button of the editor toolbar at [size]: the row is exactly [WorkspaceEditorToolbarSize.rowHeight]
 * tall. [fill]: the button takes its grid cell's whole width (multi-row mode) instead of its own.
 */
@Composable
internal fun WorkspaceEditorToolbarTextButton(
    onClick: () -> Unit,
    size: WorkspaceEditorToolbarSize,
    enabled: Boolean = true,
    fill: Boolean = false,
    /** A switch that is on (八股 while its marks are shown): tinted like a selected chip. */
    checked: Boolean = false,
    content: @Composable RowScope.() -> Unit,
) {
    // In a row of its own a min height (not a fixed one) replaces the button's 40dp minimum and leaves the
    // touch size free to grow it: STANDARD stays a 40dp button in a 48dp row. A grid cell is the button
    // itself, row tall, with no touch size that would spill into a narrow neighbouring cell.
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val face = LocalFinishes.current
    val shape = RoundedCornerShape(5.dp)
    val ink = when {
        checked -> face.actionInk
        face.control != null -> MaterialTheme.colorScheme.onSurface
        else -> MaterialTheme.colorScheme.primary
    }
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides if (fill) Dp.Unspecified else size.rowHeight) {
        TextButton(
            onClick = onClick,
            modifier = if (fill) Modifier.heightIn(min = size.rowHeight).fillMaxWidth()
            else Modifier.heightIn(min = min(size.rowHeight, 40.dp)).widthIn(min = size.minWidth),
            enabled = enabled,
            colors = ButtonDefaults.textButtonColors(contentColor = ink),
            shape = shape,
            interactionSource = source,
            contentPadding = PaddingValues(0.dp),
        ) {
            val height = if (fill) size.rowHeight else min(size.rowHeight, 40.dp)
            val cell = if (fill) Modifier.fillMaxWidth() else Modifier.widthIn(min = size.minWidth)
            val key = when {
                checked -> Modifier.keySurface(face.action, shape, pressed)
                face.control != null -> Modifier.keySurface(MaterialTheme.colorScheme.surfaceContainerHigh, shape, pressed, face.control)
                else -> Modifier
            }
            Row(
                modifier = cell.heightIn(min = height).padding(horizontal = 1.dp, vertical = 2.dp)
                    .then(key).padding(horizontal = if (fill) 1.dp else size.horizontalPadding - 1.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CompositionLocalProvider(LocalTextStyle provides LocalTextStyle.current.copy(fontSize = size.fontSize)) { content() }
            }
        }
    }
}

/** Standard / Compact / Mini, on 设置-偏好设置-工作区 and the editor's Aa sheet. */
@Composable
internal fun WorkspaceEditorToolbarSizeSelector(selected: WorkspaceEditorToolbarSize, onChange: (WorkspaceEditorToolbarSize) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        WorkspaceEditorToolbarSize.entries.forEach { size ->
            CliChoiceChip(
                label = stringResource(size.label),
                selected = size == selected,
                onClick = { onChange(size) },
            )
        }
    }
}

/** Top / Bottom for the toolbar, on 设置-偏好设置-工作区 and the editor's Aa sheet. */
@Composable
internal fun WorkspaceEditorToolbarPositionSelector(atBottom: Boolean, onChange: (Boolean) -> Unit) {
    val options = listOf(false to R.string.setting_workspace_editor_toolbar_position_top, true to R.string.setting_workspace_editor_toolbar_position_bottom)
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEach { (value, label) ->
            CliChoiceChip(
                label = stringResource(label),
                selected = atBottom == value,
                onClick = { onChange(value) },
            )
        }
    }
}

/**
 * The editor page's top bar: 48dp instead of the usual 64dp, and no file name (it sits in the status
 * bar at the bottom), so the buttons have the row to themselves.
 */
@Composable
internal fun WorkspaceEditorTopBar(
    navigation: @Composable () -> Unit,
    actions: @Composable RowScope.() -> Unit,
    title: @Composable () -> Unit = {},
) {
    AppTopBar(
        title = title,
        navigationIcon = navigation,
        actions = actions,
        expandedHeight = 48.dp,
    )
}

@Composable
internal fun WorkspaceEmbeddedFileActions(
    saving: Boolean,
    editable: Boolean,
    onSave: (() -> Unit)?,
    onCompare: (() -> Unit)?,
    onReader: (() -> Unit)?,
    onTypography: () -> Unit,
    onRevert: (() -> Unit)?,
    showingWebPreview: Boolean = false,
    onToggleWebPreview: (() -> Unit)? = null,
) {
    var menu by remember { mutableStateOf(false) }
    if (onToggleWebPreview != null) {
        AppBarAction(onClick = onToggleWebPreview) {
            Text(stringResource(if (showingWebPreview) R.string.workspace_editor_source else R.string.workspace_editor_preview))
        }
    }
    if (editable) {
        AppBarAction(onClick = { onSave?.invoke() }, enabled = onSave != null) {
            Text(
                stringResource(if (saving) R.string.workspace_editor_saving else R.string.common_save),
                modifier = Modifier.widthIn(max = 86.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
    Box {
        IconButton(onClick = { menu = true }, modifier = Modifier.testTag("workspace_editor_actions")) {
            TitleGlyph(Glyphs.Actions)
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            if (onCompare != null) DropdownMenuItem(
                text = { Text(stringResource(R.string.workspace_reference_open)) },
                onClick = { menu = false; onCompare() },
            )
            if (onReader != null) DropdownMenuItem(
                text = { Text(stringResource(R.string.workspace_reader_open)) },
                onClick = { menu = false; onReader() },
                modifier = Modifier.testTag("workspace_editor_reader"),
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.editor_typography_title)) },
                onClick = { menu = false; onTypography() },
            )
            if (onRevert != null) DropdownMenuItem(
                text = { Text(stringResource(R.string.workspace_editor_revert)) },
                onClick = { menu = false; onRevert() },
            )
        }
    }
}
