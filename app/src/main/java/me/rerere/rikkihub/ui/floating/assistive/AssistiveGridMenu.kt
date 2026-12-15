package me.rerere.rikkihub.ui.floating.assistive

import me.rerere.rikkihub.ui.components.ui.keySurface
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.theme.composerSurface
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.ui.theme.GlyphIcon
import androidx.compose.ui.graphics.Color
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.foundation.clickable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Zap
import me.rerere.hugeicons.stroke.FileAdd
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.Camera01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Eye
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.hugeicons.stroke.Globe02
import me.rerere.hugeicons.stroke.ImageToVideo
import me.rerere.hugeicons.stroke.Mic01
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.Stop
import me.rerere.hugeicons.stroke.Time02
import me.rerere.hugeicons.stroke.Translate
import me.rerere.hugeicons.stroke.UserCircle
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.assistive.AssistiveActionRef
import me.rerere.rikkihub.data.assistive.AssistiveBuiltInAction
import me.rerere.rikkihub.data.assistive.AssistiveBuiltInAction.*
import me.rerere.rikkihub.data.assistive.AssistiveMenuEntry
import me.rerere.rikkihub.data.assistive.AssistiveQuickInstruction
import me.rerere.rikkihub.ui.theme.amoledOutline

internal val AssistiveBuiltInAction.label: Int
    get() = when (this) {
        CHAT_PANEL -> R.string.assistive_chat_panel
        NEW_CHAT -> R.string.assistive_new_chat
        PREVIOUS_CHAT -> R.string.assistive_previous_chat
        HISTORY -> R.string.assistive_history
        SWITCH_ASSISTANT -> R.string.assistive_switch_assistant
        NAV_BACK -> R.string.assistive_nav_back
        SCROLL_TO_BOTTOM -> R.string.assistive_scroll_bottom
        STOP_GENERATION -> R.string.assistive_stop
        REGENERATE -> R.string.assistive_regenerate
        VOICE_INPUT -> R.string.assistive_voice
        CAMERA_SEND -> R.string.assistive_camera
        TRANSLATOR -> R.string.assistive_translate
        SCREENSHOT_TRANSLATE -> R.string.assistive_screenshot_translate
        AUTO_SCREEN_TRANSLATE -> R.string.assistive_auto_screen_translate
        MEDIA_CREATION -> R.string.assistive_media
        CAPTURE_APP_SCREEN -> R.string.assistive_capture
        TOGGLE_THEME -> R.string.assistive_toggle_theme
        TOGGLE_WEB_SERVER -> R.string.assistive_toggle_web
        OPEN_SETTINGS -> R.string.assistive_open_settings
        NOTE_NEW -> R.string.note_new
        NOTE_LIST -> R.string.notes
    }

private val AssistiveBuiltInAction.icon: ImageVector
    get() = when (this) {
        CHAT_PANEL -> HugeIcons.Sparkles
        NEW_CHAT -> HugeIcons.Add01
        PREVIOUS_CHAT, NAV_BACK -> HugeIcons.ArrowLeft01
        HISTORY -> HugeIcons.Time02
        SWITCH_ASSISTANT -> HugeIcons.UserCircle
        SCROLL_TO_BOTTOM -> HugeIcons.ArrowDown01
        STOP_GENERATION -> HugeIcons.Stop
        REGENERATE -> HugeIcons.Refresh01
        VOICE_INPUT -> HugeIcons.Mic01
        CAMERA_SEND, CAPTURE_APP_SCREEN, SCREENSHOT_TRANSLATE -> HugeIcons.Camera01
        AUTO_SCREEN_TRANSLATE -> HugeIcons.Eye
        TRANSLATOR -> HugeIcons.Translate
        MEDIA_CREATION -> HugeIcons.ImageToVideo
        TOGGLE_THEME -> HugeIcons.Sparkles
        TOGGLE_WEB_SERVER -> HugeIcons.Globe02
        OPEN_SETTINGS -> HugeIcons.Settings03
        NOTE_NEW -> HugeIcons.FileAdd
        NOTE_LIST -> HugeIcons.File02
    }

@Composable
internal fun AssistiveMenuEntry.title(instructions: List<AssistiveQuickInstruction>): String = when (this) {
    is AssistiveMenuEntry.Action -> action.title(instructions)
    is AssistiveMenuEntry.Folder -> title
}

@Composable
internal fun AssistiveActionRef.title(instructions: List<AssistiveQuickInstruction>): String = when (this) {
    is AssistiveActionRef.BuiltIn -> stringResource(action.label)
    is AssistiveActionRef.Instruction -> instructions.firstOrNull { it.id == id }?.name
        ?: stringResource(R.string.assistive_action_unavailable)
}

internal val AssistiveActionRef.icon: ImageVector
    get() = when (this) {
        is AssistiveActionRef.BuiltIn -> action.icon
        is AssistiveActionRef.Instruction -> HugeIcons.Zap
    }

@Composable
internal fun AssistiveGridMenu(
    entries: List<AssistiveMenuEntry>,
    instructions: List<AssistiveQuickInstruction>,
    inFolder: Boolean,
    onEntry: (Int, AssistiveMenuEntry) -> Unit,
    onCenter: (() -> Unit)?,
    modifier: Modifier = Modifier,
    onAdd: (() -> Unit)? = null,
    scrollable: Boolean = true,
) {
    val shape = MaterialTheme.shapes.medium
    val contentModifier = Modifier.fillMaxWidth().composerSurface(shape)
        .let { if (scrollable) it.verticalScroll(rememberScrollState()) else it }
        .padding(8.dp)
    Surface(
        modifier = modifier.widthIn(max = 252.dp).amoledOutline(shape)
            .clickable(interactionSource = null, indication = null) {}
            .testTag("assistive_grid"),
        shape = shape,
        color = Color.Transparent,
        shadowElevation = 6.dp,
    ) {
        Column(
            contentModifier,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            val cells = listOf(0, 1, 2, 7, -1, 3, 6, 5, 4)
            for (row in cells.chunked(3)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (index in row) {
                        val entry = entries.getOrNull(index)
                        Box(
                            Modifier.weight(1f).height(58.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            when {
                                index == -1 -> AssistiveMenuCell(
                                    icon = if (inFolder) HugeIcons.ArrowLeft01 else HugeIcons.Cancel01,
                                    title = stringResource(if (inFolder) R.string.assistive_nav_back else R.string.assistive_close),
                                    highlighted = true,
                                    enabled = onCenter != null,
                                    onClick = { onCenter?.invoke() },
                                )
                                entry != null -> AssistiveMenuCell(
                                    icon = when (entry) {
                                        is AssistiveMenuEntry.Action -> entry.action.icon
                                        is AssistiveMenuEntry.Folder -> HugeIcons.Folder01
                                    },
                                    title = entry.title(instructions),
                                    onClick = { onEntry(index, entry) },
                                )
                                onAdd != null && index == entries.size && entries.size < 8 -> AssistiveMenuCell(
                                    icon = HugeIcons.Add01,
                                    title = stringResource(R.string.assistive_add_action),
                                    highlighted = true,
                                    onClick = onAdd,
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
private fun AssistiveMenuCell(
    icon: ImageVector,
    title: String,
    highlighted: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val face = LocalFinishes.current
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val shape = MaterialTheme.shapes.small
    Surface(
        onClick = onClick,
        enabled = enabled,
        interactionSource = source,
        modifier = Modifier.fillMaxSize().heightIn(min = 48.dp)
            .let { if (enabled) it else it.graphicsLayer { alpha = 0.6f } },
        shape = shape,
        color = Color.Transparent,
        contentColor = if (highlighted) face.actionInk else MaterialTheme.colorScheme.onSurface,
    ) {
        Column(
            Modifier.fillMaxSize().keySurface(
                color = if (highlighted) face.action else MaterialTheme.colorScheme.surfaceContainer,
                shape = shape,
                pressed = pressed,
                surface = face.control.takeUnless { highlighted },
            ).padding(horizontal = 2.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            when (icon) {
                HugeIcons.Settings03 -> GlyphIcon(Glyphs.Settings, null, size = 23.dp)
                HugeIcons.File02 -> GlyphIcon(Glyphs.DrawerNotes, null, size = 23.dp)
                HugeIcons.ImageToVideo -> GlyphIcon(Glyphs.Media, null, size = 23.dp)
                HugeIcons.Translate -> GlyphIcon(Glyphs.Translator, null, size = 23.dp)
                else -> Icon(icon, contentDescription = null, modifier = Modifier.size(21.dp))
            }
            Text(
                title,
                style = MaterialTheme.typography.labelSmall,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
