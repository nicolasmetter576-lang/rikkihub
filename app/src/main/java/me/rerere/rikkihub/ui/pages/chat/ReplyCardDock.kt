package me.rerere.rikkihub.ui.pages.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.DragDropVertical
import me.rerere.hugeicons.stroke.MessageEdit01
import me.rerere.hugeicons.stroke.SlidersHorizontal
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.TranslationRunner
import me.rerere.rikkihub.data.ai.supportsTextTranslation
import me.rerere.rikkihub.data.ai.translationModel
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.model.QuickMessage
import me.rerere.rikkihub.ui.components.ai.ModelListSheet
import me.rerere.rikkihub.ui.components.ai.rememberModelListState
import me.rerere.rikkihub.ui.components.richtext.SelectedText
import me.rerere.rikkihub.ui.components.ui.LoadingTrack
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.rememberDraftSheetState
import me.rerere.rikkihub.ui.components.ui.toast.ToastAction
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.hooks.ReplyNote
import me.rerere.rikkihub.ui.hooks.inReadingOrder
import me.rerere.rikkihub.ui.pages.translator.TranslationLanguageSelector
import me.rerere.rikkihub.ui.theme.LocalDesign
import me.rerere.rikkihub.ui.theme.amoledOutlineBorder
import me.rerere.rikkihub.ui.theme.composerSurface
import me.rerere.rikkihub.ui.theme.dockedComposerTopSeam
import me.rerere.rikkihub.utils.writeClipboardText
import org.koin.compose.koinInject
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState
import java.util.Locale
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid
import me.rerere.rikkihub.ui.theme.AppIcon as Icon

private val DefaultPresets = listOf(
    Triple("6e6f7465-0000-4000-8000-000000000001", R.string.note_preset_ok, R.string.note_preset_ok_content),
    Triple("6e6f7465-0000-4000-8000-000000000002", R.string.note_preset_no, R.string.note_preset_no_content),
    Triple("6e6f7465-0000-4000-8000-000000000003", R.string.note_preset_more, R.string.note_preset_more_content),
    Triple("6e6f7465-0000-4000-8000-000000000004", R.string.note_preset_plain, R.string.note_preset_plain_content),
)

@Composable
private fun notePresets(): List<QuickMessage> = LocalSettings.current.notePresets
    ?: DefaultPresets.map { (id, title, content) -> QuickMessage(Uuid.parse(id), stringResource(title), stringResource(content)) }

private val QuickMessage.label get() = title.trim().ifEmpty { content.trim() }

/** 批注卡和译文卡，打开时占用输入栏的位置。 */
@Composable
internal fun ReplyCardDock(replies: ReplySelection, onAnnotate: ((SelectedText) -> Unit)?) {
    val inset = LocalDesign.current.composerInset
    val shape = if (inset == 0.dp) RectangleShape else MaterialTheme.shapes.medium
    Box(Modifier.fillMaxWidth().imePadding().testTag("reply_card")) {
        Surface(
            modifier = Modifier
                .then(if (inset > 0.dp) Modifier.navigationBarsPadding() else Modifier)
                .padding(horizontal = inset)
                .padding(bottom = if (inset == 0.dp) 0.dp else 4.dp)
                .fillMaxWidth()
                .clip(shape),
            shape = shape,
            color = androidx.compose.ui.graphics.Color.Transparent,
            border = if (inset == 0.dp) null else amoledOutlineBorder(),
        ) {
            Column(
                Modifier
                    .composerSurface(shape)
                    .then(
                        if (inset == 0.dp) Modifier.dockedComposerTopSeam().windowInsetsPadding(
                            WindowInsets.navigationBars.exclude(WindowInsets.ime).only(WindowInsetsSides.Bottom),
                        ) else Modifier,
                    )
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                    when (val card = replies.card) {
                        is ReplyCard.Note -> NoteCard(replies, card)
                        is ReplyCard.Translation -> TranslationCard(replies, card, onAnnotate)
                        null -> Unit
                    }
                }
            }
        }
    }
}

@Composable
private fun CardButton(icon: ImageVector, label: String, tag: String, enabled: Boolean = true, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(38.dp).testTag(tag)) {
        Icon(icon, label, Modifier.size(20.dp))
    }
}

@Composable
private fun NoteCard(replies: ReplySelection, card: ReplyCard.Note) {
    val presets = notePresets()
    var managing by rememberSaveable { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(card) { focus.requestFocus() }
    Row(verticalAlignment = Alignment.CenterVertically) {
        LazyRow(
            Modifier.weight(1f).testTag("note_presets"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(presets) { preset ->
                Surface(
                    onClick = { replies.usePreset(preset, presets) },
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Text(
                        preset.label,
                        Modifier.widthIn(max = 150.dp).padding(horizontal = 11.dp, vertical = 7.dp),
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            item {
                if (presets.isEmpty()) TextButton(onClick = { managing = true }) { Text(stringResource(R.string.note_preset_add)) }
                else CardButton(HugeIcons.SlidersHorizontal, stringResource(R.string.note_preset_manage), "note_preset_manage") { managing = true }
            }
        }
        if (card.original != null) {
            val undo = rememberNoteUndo(replies)
            CardButton(HugeIcons.Delete01, stringResource(R.string.delete), "note_delete") { undo(setOf(card.draft.id)) }
        }
        CardButton(HugeIcons.Cancel01, stringResource(R.string.cancel), "note_cancel", onClick = replies::cancel)
    }
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(Modifier.padding(start = 12.dp, end = 5.dp, top = 5.dp, bottom = 5.dp), verticalAlignment = Alignment.Bottom) {
            val style = MaterialTheme.typography.bodyLarge.copy(color = LocalContentColor.current)
            BasicTextField(
                state = card.field,
                modifier = Modifier.weight(1f).align(Alignment.CenterVertically).focusRequester(focus).testTag("note_input"),
                textStyle = style,
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 4),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                decorator = { inner ->
                    if (card.field.text.isEmpty()) {
                        Text(stringResource(R.string.reply_note_placeholder), style = style, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    inner()
                },
            )
            FilledIconButton(
                onClick = { replies.close() },
                enabled = card.field.text.isNotBlank(),
                shape = CircleShape,
                modifier = Modifier.padding(start = 6.dp).size(34.dp).testTag("note_save"),
            ) { Icon(HugeIcons.Tick01, stringResource(R.string.common_save), Modifier.size(20.dp)) }
        }
    }
    if (managing) NotePresetsSheet(presets) { managing = false }
}

/** 删除后给一次撤销的机会。 */
@Composable
private fun rememberNoteUndo(replies: ReplySelection): (Set<Uuid>) -> Unit {
    val toaster = LocalToaster.current
    val context = LocalContext.current
    return remember(replies, toaster, context) {
        { ids ->
            val removed = replies.remove(ids)
            if (removed.isNotEmpty()) toaster.show(
                context.getString(R.string.reply_notes_removed, removed.size),
                type = ToastType.Info,
                duration = 6.seconds,
                action = ToastAction(context.getString(R.string.reply_note_undo)) { replies.restore(removed) },
            )
        }
    }
}

/** 选中的本来就是目标语言时改译成英文，免得原样返回。 */
private fun targetLanguage(text: String, preferred: Locale): Locale {
    val letters = text.filter(Char::isLetter)
    fun mostly(vararg scripts: Character.UnicodeScript) =
        letters.count { Character.UnicodeScript.of(it.code) in scripts } * 2 > letters.length
    val kana = letters.any {
        val script = Character.UnicodeScript.of(it.code)
        script == Character.UnicodeScript.HIRAGANA || script == Character.UnicodeScript.KATAKANA
    }
    val same = when (preferred.language) {
        "zh" -> !kana && mostly(Character.UnicodeScript.HAN)
        "ja" -> kana && mostly(Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA)
        "ko" -> mostly(Character.UnicodeScript.HANGUL)
        else -> false
    }
    return if (same) Locale.ENGLISH else preferred
}

@Composable
private fun TranslationCard(replies: ReplySelection, card: ReplyCard.Translation, onAnnotate: ((SelectedText) -> Unit)?) {
    val settings = LocalSettings.current
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val store = koinInject<SettingsStore>()
    val runner = koinInject<TranslationRunner>()
    val ready = settings.translationModel() != null
    val picker = rememberModelListState(settings.translateModeId, settings.providers, ModelType.CHAT, Model::supportsTextTranslation)
    var language by remember(card) {
        mutableStateOf(targetLanguage(card.selected.text, Locale.forLanguageTag(settings.translateTargetLanguage)))
    }
    var attempt by remember(card) { mutableIntStateOf(0) }
    var text by remember(card) { mutableStateOf("") }
    var running by remember(card) { mutableStateOf(ready) }
    var failure by remember(card) { mutableStateOf<String?>(null) }
    LaunchedEffect(card, language, attempt, ready, settings.translateModeId) {
        if (!ready) return@LaunchedEffect
        text = ""
        failure = null
        running = true
        try {
            val result = runner.translate(
                sourceText = card.selected.text,
                targetLanguage = language,
                onStreamUpdate = { text = it },
                sentence = card.selected.sentence,
            )
            if (text.isBlank()) failure = context.getString(R.string.floating_translate_empty_result)
            if (result?.historySaveError != null) {
                toaster.show(context.getString(R.string.floating_translate_history_save_failed), type = ToastType.Warning)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = e.message?.takeIf { it.isNotBlank() } ?: context.getString(R.string.workspace_translate_failed)
        }
        running = false
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) { TranslationLanguageSelector(language) { language = it } }
        CardButton(HugeIcons.Copy01, stringResource(R.string.copy), "translation_copy", enabled = !running && text.isNotBlank()) {
            context.writeClipboardText(text)
            toaster.show(context.getString(R.string.copied), type = ToastType.Success)
        }
        if (onAnnotate != null && card.message != null) {
            CardButton(HugeIcons.MessageEdit01, stringResource(R.string.reply_note), "translation_note") { onAnnotate(card.selected) }
        }
        CardButton(HugeIcons.Cancel01, stringResource(R.string.workspace_terminal_close), "translation_close") { replies.close() }
    }
    Box(Modifier.fillMaxWidth().height(3.dp)) { if (running) LoadingTrack(Modifier.fillMaxWidth()) }
    Column(
        Modifier.fillMaxWidth().heightIn(min = 44.dp, max = 240.dp).verticalScroll(rememberScrollState())
            .padding(start = 6.dp, end = 6.dp, bottom = 4.dp),
    ) {
        if (text.isNotBlank()) SelectionContainer {
            Text(text, Modifier.testTag("translation_text"), style = MaterialTheme.typography.bodyLarge)
        }
        if (!ready) TextButton(onClick = picker::open) { Text(stringResource(R.string.model_list_select_model)) }
        failure?.let { message ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(message, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { attempt++ }) { Text(stringResource(R.string.workspace_editor_retry)) }
            }
        }
    }
    ModelListSheet(state = picker, currentCliEffort = settings.translateCliEffort, onSelectWithEffort = { model, effort ->
        scope.launch { store.tryUpdate { it.copy(translateModeId = model.id, translateCliEffort = effort) } }
    })
}

/** 输入栏里的「N 条批注」，点开逐条查看。没有批注时不占位置。 */
@Composable
internal fun ReplyNotesRow(replies: ReplySelection, onLocate: (ReplyNote) -> Unit) {
    val notes = replies.input.notes
    if (notes.isEmpty()) return
    var listing by rememberSaveable { mutableStateOf(false) }
    val remove = rememberNoteUndo(replies)
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Surface(
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 2.dp).testTag("reply_notes"),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Row(
                    Modifier.clickable { listing = true }.padding(start = 10.dp, end = 4.dp, top = 7.dp, bottom = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(HugeIcons.MessageEdit01, null, Modifier.size(17.dp))
                    Text(stringResource(R.string.reply_notes_count, notes.size), style = MaterialTheme.typography.labelLarge)
                }
                IconButton(onClick = { remove(notes.mapTo(mutableSetOf()) { it.id }) }, modifier = Modifier.size(32.dp)) {
                    Icon(HugeIcons.Cancel01, stringResource(R.string.reply_notes_clear), Modifier.size(15.dp))
                }
            }
        }
    }
    if (listing) ModalBottomSheet(onDismissRequest = { listing = false }) {
        // 弹出提示会被面板挡住，撤销放在面板里
        var deleted by remember { mutableStateOf(emptyList<ReplyNote>()) }
        Row(
            Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(start = 16.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.reply_notes_count, notes.size),
                Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium,
            )
            if (deleted.isNotEmpty()) TextButton(
                onClick = {
                    replies.restore(deleted.takeLast(1))
                    deleted = deleted.dropLast(1)
                },
                modifier = Modifier.testTag("reply_note_undo"),
            ) { Text(stringResource(R.string.reply_note_undo)) }
        }
        LazyColumn(Modifier.fillMaxWidth().padding(horizontal = 8.dp).testTag("reply_notes_list")) {
            items(notes.inReadingOrder(), key = { it.id }) { note ->
                Row(Modifier.animateItem(), verticalAlignment = Alignment.CenterVertically) {
                    Column(
                        Modifier.weight(1f).clip(MaterialTheme.shapes.small).clickable {
                            listing = false
                            onLocate(note)
                        }.padding(horizontal = 8.dp, vertical = 9.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            note.quote, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                        Text(note.note, style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                    CardButton(HugeIcons.MessageEdit01, stringResource(R.string.edit), "reply_note_edit") {
                        listing = false
                        replies.edit(note.id)
                    }
                    CardButton(HugeIcons.Delete01, stringResource(R.string.delete), "reply_note_delete") {
                        if (notes.size == 1) remove(setOf(note.id)) else deleted = deleted + replies.remove(setOf(note.id))
                    }
                }
            }
        }
    }
}

/** 批注选项的新建、修改、排序和删除。 */
@Composable
private fun NotePresetsSheet(presets: List<QuickMessage>, onDismiss: () -> Unit) {
    val store = koinInject<SettingsStore>()
    val scope = rememberCoroutineScope()
    var order by remember(presets) { mutableStateOf(presets) }
    var editing by remember { mutableStateOf<QuickMessage?>(null) }
    var beforeDelete by remember { mutableStateOf<List<QuickMessage>?>(null) }
    fun save(next: List<QuickMessage>) {
        order = next
        beforeDelete = null
        scope.launch { if (!store.tryUpdate { it.copy(notePresets = next) }) order = presets }
    }
    var title by remember(editing) { mutableStateOf(editing?.title.orEmpty()) }
    var content by remember(editing) { mutableStateOf(editing?.content.orEmpty()) }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberDraftSheetState(
            dirty = editing?.let { it.title != title || it.content != content } == true,
            onDiscard = onDismiss,
        ),
        sheetGesturesEnabled = editing == null,
        modifier = Modifier.testTag("note_presets_sheet"),
    ) {
        Column(Modifier.fillMaxWidth().imePadding().padding(horizontal = 12.dp).padding(bottom = 12.dp)) {
            val current = editing
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (current != null) IconButton(onClick = { editing = null }, modifier = Modifier.size(38.dp)) {
                    Icon(HugeIcons.ArrowLeft01, stringResource(R.string.back), Modifier.size(20.dp))
                }
                Text(
                    stringResource(when {
                        current == null -> R.string.note_presets
                        order.any { it.id == current.id } -> R.string.note_preset_edit
                        else -> R.string.note_preset_add
                    }),
                    Modifier.weight(1f).padding(horizontal = 4.dp),
                    style = MaterialTheme.typography.titleMedium,
                )
                if (current == null) {
                    beforeDelete?.let { previous ->
                        TextButton(onClick = { save(previous) }, modifier = Modifier.testTag("note_preset_undo")) {
                            Text(stringResource(R.string.reply_note_undo))
                        }
                    }
                    TextButton(onClick = { editing = QuickMessage() }, modifier = Modifier.testTag("note_preset_new")) {
                        Icon(HugeIcons.Add01, null, Modifier.size(17.dp))
                        Text(stringResource(R.string.quick_new), Modifier.padding(start = 4.dp))
                    }
                } else {
                    TextButton(
                        enabled = content.isNotBlank(),
                        onClick = {
                            val saved = current.copy(title = title.trim(), content = content.trim())
                            save(if (order.any { it.id == saved.id }) order.map { if (it.id == saved.id) saved else it } else order + saved)
                            editing = null
                        },
                        modifier = Modifier.testTag("note_preset_save"),
                    ) { Text(stringResource(R.string.common_save)) }
                }
            }
            if (current != null) {
                OutlinedTextField(
                    value = title, onValueChange = { title = it }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("note_preset_title"),
                    label = { Text(stringResource(R.string.assistant_page_quick_message_title)) },
                    placeholder = { Text(stringResource(R.string.note_preset_title_hint)) },
                )
                OutlinedTextField(
                    value = content, onValueChange = { content = it }, minLines = 3, maxLines = 8,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp).testTag("note_preset_content"),
                    label = { Text(stringResource(R.string.note_preset_content)) },
                )
                return@Column
            }
            if (order.isEmpty()) Text(
                stringResource(R.string.note_presets_empty),
                Modifier.padding(horizontal = 4.dp, vertical = 12.dp),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val list = rememberLazyListState()
            val reorder = rememberReorderableLazyListState(list) { from, to ->
                order = order.toMutableList().apply { add(to.index, removeAt(from.index)) }
            }
            LazyColumn(state = list, modifier = Modifier.fillMaxWidth()) {
                items(order, key = { it.id }) { preset ->
                    ReorderableItem(reorder, key = preset.id) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                Modifier.size(width = 32.dp, height = 44.dp).draggableHandle(onDragStopped = { save(order) }),
                                contentAlignment = Alignment.Center,
                            ) { Icon(HugeIcons.DragDropVertical, stringResource(R.string.prompt_layout_drag), Modifier.size(18.dp)) }
                            Column(
                                Modifier.weight(1f).clip(MaterialTheme.shapes.small).clickable { editing = preset }
                                    .padding(horizontal = 6.dp, vertical = 7.dp),
                            ) {
                                Text(preset.label, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    preset.content, style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                            }
                            CardButton(HugeIcons.Delete01, stringResource(R.string.delete) + " · " + preset.label, "note_preset_delete") {
                                val previous = order
                                save(previous - preset)
                                beforeDelete = previous
                            }
                        }
                    }
                }
            }
        }
    }
}
