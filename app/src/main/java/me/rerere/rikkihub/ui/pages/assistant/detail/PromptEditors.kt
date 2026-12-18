package me.rerere.rikkihub.ui.pages.assistant.detail

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.EntryPlacement
import me.rerere.rikkihub.data.model.placement
import me.rerere.rikkihub.data.model.withEntryUpdated
import me.rerere.rikkihub.data.model.withPlacement
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.tavern.core.PromptRole
import me.rerere.tavern.prompt.PromptEntry
import me.rerere.tavern.prompt.PromptPreset

/** 保存后等到预设回传再撤下草稿，避免切换页面或上一笔保存回传时闪回旧正文。 */
internal class PromptDrafts(private val onUpdate: ((Assistant) -> Assistant) -> Unit) {
    private data class Draft(val original: String, val text: String, val submitted: String? = null)
    private val drafts = mutableStateMapOf<String, Draft>()

    fun overlay(entries: List<PromptEntry>): List<PromptEntry> = if (drafts.isEmpty()) entries else entries.map { entry ->
        drafts[entry.identifier]?.let { entry.copy(content = it.text) } ?: entry
    }

    fun edit(entry: PromptEntry, value: String) {
        val id = entry.identifier
        val draft = drafts[id]?.copy(text = value) ?: Draft(entry.content.orEmpty(), value)
        if (draft.submitted == null && value == draft.original) drafts.remove(id)
        else drafts[id] = draft
    }

    fun hasPendingEdit(id: String): Boolean = drafts[id]?.let { it.text != it.submitted } == true

    fun commit(id: String) {
        val draft = drafts[id] ?: return
        if (draft.text == draft.submitted) return
        drafts[id] = draft.copy(submitted = draft.text)
        onUpdate { latest ->
            latest.copy(promptPreset = latest.promptPreset.withEntryUpdated(id) { it.copy(content = draft.text) })
        }
    }

    fun sync(preset: PromptPreset) {
        drafts.toMap().forEach { (id, draft) ->
            val entry = preset.prompts.firstOrNull { it.identifier == id }
            when {
                entry == null || entry.content == draft.text && draft.submitted == null -> drafts.remove(id)
                draft.submitted == null -> drafts[id] = draft.copy(original = entry.content.orEmpty())
                entry.content == draft.submitted -> {
                    if (draft.text == draft.submitted) drafts.remove(id)
                    else drafts[id] = Draft(draft.submitted, draft.text)
                }
            }
        }
    }
}

@Composable
internal fun SeamlessMergedPromptEditor(
    entries: List<PromptEntry>,
    drafts: PromptDrafts,
    focusId: String?,
    onFocused: (String) -> Unit,
    modifier: Modifier = Modifier,
    onFocusHandled: () -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.medium
    if (entries.isEmpty()) {
        Text(
            stringResource(R.string.prompt_layout_empty_merged),
            Modifier.padding(vertical = 12.dp),
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
        )
        return
    }
    BoxWithConstraints(
        modifier.clip(shape).background(colors.surfaceContainerLowest)
            .border(.65.dp, colors.outlineVariant, shape),
    ) {
        // 手机整页滚动，只有宽屏的定高右栏需要独立滚动。
        val labelWidth = maxWidth * .75f
        val bounded = constraints.hasBoundedHeight
        val scroll = if (bounded) Modifier.verticalScroll(rememberScrollState()) else Modifier
        val singleHeight = if (bounded) (maxHeight - 20.dp).coerceAtLeast(0.dp) else 240.dp
        Column(Modifier.fillMaxWidth().then(scroll).padding(horizontal = 6.dp, vertical = 10.dp)) {
            entries.forEachIndexed { index, entry ->
                key(entry.identifier) {
                    if (index > 0) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 3.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Canvas(Modifier.weight(1f).height(1.dp)) {
                                drawLine(
                                    colors.outlineVariant, Offset(0f, center.y), Offset(size.width, center.y),
                                    strokeWidth = 1.dp.toPx(),
                                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())),
                                )
                            }
                            val title = entryTitle(entry)
                            Text(
                                if ((entry.role ?: PromptRole.SYSTEM) == PromptRole.SYSTEM) title
                                else "$title · ${roleLabel(entry.role)}",
                                modifier = Modifier.widthIn(max = labelWidth),
                                color = colors.onSurfaceVariant.copy(alpha = .7f),
                                fontSize = 11.sp, lineHeight = 15.sp,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    PromptBody(
                        entry, drafts,
                        modifier = Modifier.fillMaxWidth().heightIn(min = if (entries.size == 1) singleHeight else 0.dp),
                        showFocusBar = entries.size > 1,
                        requestFocus = entry.identifier == focusId,
                        onFocused = { onFocused(entry.identifier) },
                        onFocusHandled = onFocusHandled,
                    )
                }
            }
        }
    }
}

@Composable
private fun PromptBody(
    entry: PromptEntry,
    drafts: PromptDrafts,
    modifier: Modifier,
    showFocusBar: Boolean = false,
    requestFocus: Boolean = false,
    onFocused: () -> Unit = {},
    onFocusHandled: () -> Unit = {},
) {
    val id = entry.identifier
    val colors = MaterialTheme.colorScheme
    val title = entryTitle(entry)
    val style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 23.sp, color = colors.onSurface)
    val focus = remember { FocusRequester() }
    val reveal = remember { BringIntoViewRequester() }
    var focused by remember { mutableStateOf(false) }
    LaunchedEffect(requestFocus) {
        if (requestFocus) {
            focus.requestFocus()
            reveal.bringIntoView(Rect(0f, 0f, 1f, 1f))
            onFocusHandled()
        }
    }
    if (drafts.hasPendingEdit(id)) {
        LaunchedEffect(entry.content) {
            delay(300)
            drafts.commit(id)
        }
    }
    DisposableEffect(drafts, id) {
        onDispose { drafts.commit(id) }
    }

    BasicTextField(
        value = entry.content.orEmpty(),
        onValueChange = { drafts.edit(entry, it) },
        textStyle = style,
        cursorBrush = SolidColor(colors.primary),
        modifier = modifier
            .semantics { contentDescription = title }
            .focusRequester(focus)
            .bringIntoViewRequester(reveal)
            .onFocusChanged {
                if (it.isFocused) onFocused() else if (focused) drafts.commit(id)
                focused = it.isFocused
            }
            .drawBehind {
                if (showFocusBar && focused) {
                    val x = 1.dp.toPx()
                    drawLine(colors.primary, Offset(x, 0f), Offset(x, size.height), 2.dp.toPx())
                }
            }
            .padding(horizontal = 7.dp, vertical = 3.dp),
        decorationBox = { field ->
            Box {
                if (entry.content.isNullOrEmpty()) {
                    Text(title, style = style, color = colors.onSurfaceVariant.copy(alpha = .5f))
                }
                field()
            }
        },
    )
}

@Composable
internal fun SinglePromptEditor(
    entry: PromptEntry,
    drafts: PromptDrafts,
    wide: Boolean,
    onAdvanced: () -> Unit,
    onUpdate: ((Assistant) -> Assistant) -> Unit,
    modifier: Modifier = Modifier,
) {
    val id = entry.identifier
    fun change(transform: (PromptEntry) -> PromptEntry) {
        onUpdate { it.copy(promptPreset = it.promptPreset.withEntryUpdated(id, transform)) }
    }
    key(id) {
        val colors = MaterialTheme.colorScheme
        val title = if (entry.name.isNullOrBlank()) "" else entryTitle(entry)
        var name by remember(title) { mutableStateOf(title) }
        var renamed by remember(title) { mutableStateOf(false) }
        val nameLabel = stringResource(R.string.prompt_layout_entry_name)
        fun saveName() {
            val value = name
            if (renamed && value != title) change { it.copy(name = value) }
            renamed = false
        }
        DisposableEffect(title) {
            onDispose { saveName() }
        }
        Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 40.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                BasicTextField(
                    value = name,
                    onValueChange = {
                        name = it
                        renamed = true
                    },
                    modifier = Modifier.weight(1f).semantics { contentDescription = nameLabel }
                        .onFocusChanged { if (!it.isFocused) saveName() }
                        .border(.65.dp, colors.outlineVariant, MaterialTheme.shapes.small).padding(8.dp),
                    singleLine = true,
                    textStyle = MaterialTheme.typography.titleSmall.copy(color = colors.onSurface),
                    cursorBrush = SolidColor(colors.primary),
                    decorationBox = { field ->
                        Box {
                            if (name.isEmpty()) Text(nameLabel, color = colors.onSurfaceVariant, maxLines = 1)
                            field()
                        }
                    },
                )
                val current = entry.role ?: PromptRole.SYSTEM
                Row(Modifier.weight(1.45f), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    PromptRole.entries.forEach { role ->
                        CliChoiceChip(
                            roleLabel(role), current == role, { change { it.copy(role = role) } },
                            Modifier.weight(1f),
                        )
                    }
                }
                CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                    IconButton(
                        onClick = {
                            saveName()
                            drafts.commit(id)
                            onAdvanced()
                        },
                        modifier = Modifier.size(34.dp),
                    ) {
                        Icon(HugeIcons.Settings03, stringResource(R.string.prompt_layout_advanced), Modifier.size(18.dp))
                    }
                }
            }
            if (wide) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    CliChoiceChip(
                        stringResource(R.string.prompt_layout_position_relative),
                        entry.placement == EntryPlacement.RELATIVE,
                        { change { it.withPlacement(EntryPlacement.RELATIVE) } },
                    )
                    CliChoiceChip(
                        stringResource(R.string.prompt_layout_position_in_chat),
                        entry.placement == EntryPlacement.IN_CHAT,
                        { change { it.withPlacement(EntryPlacement.IN_CHAT) } },
                    )
                }
            }
            PromptBody(
                entry, drafts,
                Modifier.fillMaxSize().clip(MaterialTheme.shapes.medium).background(colors.surfaceContainerLowest)
                    .border(.65.dp, colors.outlineVariant, MaterialTheme.shapes.medium).padding(6.dp),
            )
        }
    }
}

@Composable
internal fun PromptEditSheet(
    entry: PromptEntry,
    entries: List<PromptEntry>,
    drafts: PromptDrafts,
    onSelect: (String) -> Unit,
    onAdvanced: () -> Unit,
    onDismiss: () -> Unit,
    onUpdate: ((Assistant) -> Assistant) -> Unit,
) {
    val editable = entries.filter { it.marker != true }
    val index = editable.indexOfFirst { it.identifier == entry.identifier }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(.85f)
                .imePadding(),
        ) {
            SinglePromptEditor(
                entry, drafts, wide = false,
                onAdvanced = onAdvanced,
                onUpdate = onUpdate,
                modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = AppSpacing.sm),
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = AppSpacing.sm),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = { onSelect(editable[index - 1].identifier) }, enabled = index > 0) {
                    Icon(HugeIcons.ArrowLeft01, null, Modifier.size(16.dp))
                    Text(stringResource(R.string.prompt_layout_previous))
                }
                Text("${index + 1} / ${editable.size}", style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { onSelect(editable[index + 1].identifier) }, enabled = index < editable.lastIndex) {
                    Text(stringResource(R.string.prompt_layout_next))
                    Icon(HugeIcons.ArrowRight01, null, Modifier.size(16.dp))
                }
            }
        }
    }
}
