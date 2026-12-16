package me.rerere.rikkihub.ui.pages.chat.board

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Delete02
import me.rerere.hugeicons.stroke.DragDropVertical
import me.rerere.hugeicons.stroke.Pin
import me.rerere.hugeicons.stroke.PinOff
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.board.BoardMap
import me.rerere.rikkihub.data.board.BoardOp
import me.rerere.rikkihub.data.board.BoardPackCodec
import me.rerere.rikkihub.data.board.BoardPanelType
import me.rerere.rikkihub.data.board.BoardPlayerView
import me.rerere.rikkihub.data.board.BoardReachableAssets
import me.rerere.rikkihub.data.board.boardContentHash
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.data.repository.BoardView
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.switchItem
import me.rerere.rikkihub.ui.components.ui.toast.ToastAction
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.utils.JsonInstantPretty
import me.rerere.rikkihub.utils.writeClipboardText
import org.koin.compose.koinInject
import sh.calvin.reorderable.ReorderableColumn
import java.io.File
import kotlin.uuid.Uuid

private const val NEW_PANEL = ""

@Serializable
private data class PanelForm(
    val revision: String?,
    val title: String,
    val type: BoardPanelType,
    val content: String,
    val dock: String,
    val dockOnly: Boolean,
    val tray: Boolean,
    val background: Boolean,
    val locked: Boolean,
)

@Serializable
private data class SourceDraft(val revision: String?, val text: String)

@Serializable
private data class FieldDraft(val original: JsonPrimitive, val array: String?, val text: String)

@Serializable
private data class EditorDraft(
    val tab: Int = 0,
    val panelId: String? = null,
    val fieldId: String? = null,
    val raw: Boolean = false,
    val panels: Map<String, PanelForm> = emptyMap(),
    val fields: Map<String, FieldDraft> = emptyMap(),
    val state: SourceDraft? = null,
    val operations: SourceDraft? = null,
    val offsets: Map<String, Int> = emptyMap(),
    val expanded: Set<String> = emptySet(),
) {
    val dirty get() = panels.isNotEmpty() || fields.isNotEmpty() || state != null || operations != null
}

private data class StateField(
    val id: String,
    val path: List<String>,
    val label: String,
    val value: JsonPrimitive,
    val max: String?,
    val array: String?,
) {
    fun replace(state: JsonObject, newValue: JsonPrimitive): JsonObject {
        fun at(node: JsonElement, i: Int): JsonElement {
            if (i == path.size) return newValue
            val key = path[i]
            return when (node) {
                is JsonObject -> JsonObject(node + (key to at(node.getValue(key), i + 1)))
                is JsonArray -> JsonArray(node.toMutableList().also { it[key.toInt()] = at(node[key.toInt()], i + 1) })
                is JsonPrimitive -> error("Not a container")
            }
        }
        return at(state, 0) as JsonObject
    }
}

private fun BoardView.editableFields(): List<StateField> {
    val visible = if (settings.revealHidden) snapshot.state else BoardPlayerView(snapshot, blobs).snapshot.state
    val fields = mutableListOf<StateField>()
    fun visit(
        full: JsonElement,
        shown: JsonElement,
        path: List<String>,
        keys: List<String>,
        label: String = "",
        max: String? = null,
        array: String? = null,
    ) {
        when (shown) {
            is JsonPrimitive -> if (shown == full && shown !is JsonNull) {
                val id = JsonArray(keys.map { JsonPrimitive(it) }).toString()
                fields.add(StateField(id, path, label, shown, max, array))
            }
            is JsonObject -> {
                val rowTitle = listOf("label", "name", "title").firstNotNullOfOrNull {
                    (shown[it] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
                }
                for ((k, item) in shown) {
                    if (k == "id") continue
                    val original = (full as JsonObject)[k] ?: continue
                    val value = k == "value" && rowTitle != null
                    visit(
                        original, item, path + k, keys + k,
                        if (rowTitle == null) k else if (value) rowTitle else "$rowTitle · $k",
                        if (value) (shown["max"] as? JsonPrimitive)?.contentOrNull else null, array,
                    )
                }
            }
            is JsonArray -> {
                val rows = full as JsonArray
                val byId = rows.withIndex().groupBy { (it.value as? JsonObject)?.get("id") as? JsonPrimitive }
                val fingerprint by lazy { boardContentHash(rows.toString()) }
                shown.forEachIndexed { i, row ->
                    val rowId = ((row as? JsonObject)?.get("id") as? JsonPrimitive)?.takeIf { !it.contentOrNull.isNullOrBlank() }
                    val stable = rowId?.let { byId[it]?.singleOrNull() }
                    // Filtering can shift offsets. Without an unambiguous id only an unchanged array can be addressed.
                    if (stable == null && rows.size != shown.size) return@forEachIndexed
                    val index = stable?.index ?: i
                    visit(
                        rows[index], row, path + index.toString(), keys + if (stable == null) "#$index" else "@$rowId",
                        "$label · ${i + 1}", array = if (stable != null) array else fingerprint,
                    )
                }
            }
        }
    }
    visit(snapshot.state, visible, emptyList(), emptyList())
    return fields.sortedBy { if (it.path.first() == "meters" && it.path.last() == "value") 0 else 1 }
}

private fun formatted(source: String): String = runCatching {
    JsonInstantPretty.encodeToString(JsonElement.serializer(), JsonInstant.parseToJsonElement(source))
}.getOrDefault(source)

private fun panelInput(panel: DisplayPanel?, revision: String?): PanelForm {
    val component = panel?.type == BoardPanelType.COMPONENT
    return PanelForm(
        revision, panel?.title.orEmpty(), panel?.type ?: BoardPanelType.FREE,
        panel?.content.orEmpty().let { if (component) formatted(it) else it },
        panel?.dock.orEmpty().let { if (component) formatted(it) else it },
        panel?.dockOnly == true, panel?.tray == true, panel?.background == true, panel?.userLocked == true,
    )
}

private fun panelSource(text: String, type: BoardPanelType, original: String?): String {
    if (type != BoardPanelType.COMPONENT || text.isBlank()) return text
    if (original != null && text == formatted(original)) return original
    return JsonInstant.parseToJsonElement(text).toString()
}

@Composable
internal fun BoardEditSheet(
    board: ChatBoard,
    view: BoardView,
    onLaunchExport: (fileName: String, json: String) -> Unit,
) {
    val repository: BoardRepository = koinInject()
    val scope: AppScope = koinInject()
    val id = view.board.id
    val owner = "${board.conversationId}-${view.settings.revealHidden}"
    val path = view.resolvedPath
    val branch = remember(owner, path) { repository.editorDraftKey(owner, path) }
    key(board, id, branch) {
        var prior by remember { mutableStateOf(branch) }
        val saved = produceState<Result<EditorDraft>?>(null) {
            value = try {
                val draft = withContext(Dispatchers.IO) {
                    repository.loadEditorDraft(id, owner, path)?.let { (key, text) ->
                        prior = key
                        JsonInstant.decodeFromString(EditorDraft.serializer(), text)
                    } ?: EditorDraft()
                }
                Result.success(draft)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }.value
        if (saved != null) ModalBottomSheet(
            onDismissRequest = { board.sheet = null },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            sheetGesturesEnabled = !board.saving,
        ) {
            var recover by remember { mutableStateOf(false) }
            val loaded = saved.getOrNull() ?: if (recover) EditorDraft() else null
            if (loaded == null) {
                Text(
                    stringResource(R.string.board_form_draft_failed),
                    modifier = Modifier.padding(12.dp),
                )
                TextButton(onClick = { recover = true }) { Text(stringResource(R.string.board_form_restore)) }
            } else {
                val draft = remember { mutableStateOf(loaded) }
                var failure by remember { mutableStateOf(false) }
                var stored by remember { mutableStateOf(loaded.dirty) }
                val errorText = stringResource(R.string.board_form_draft_failed)
                suspend fun persist(value: EditorDraft) {
                    if (!value.dirty && !stored) return
                    try {
                        stored = true
                        failure = !repository.saveEditorDraft(id, branch, prior) {
                            if (value.dirty) JsonInstant.encodeToString(EditorDraft.serializer(), value) else null
                        }
                        if (!failure) {
                            prior = branch
                            stored = value.dirty
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        failure = true
                    }
                    if (failure) board.error = errorText
                }
                val pending = draft.value
                LaunchedEffect(pending) {
                    if (pending.dirty) delay(260)
                    persist(pending)
                }
                DisposableEffect(Unit) {
                    onDispose {
                        val finalDraft = draft.value
                        scope.launch(Dispatchers.Main.immediate) { persist(finalDraft) }
                    }
                }
                EditorContent(board, view, draft, failure, onLaunchExport)
            }
        }
    }
}

@Composable
private fun EditorContent(
    board: ChatBoard,
    view: BoardView,
    draft: MutableState<EditorDraft>,
    draftFailed: Boolean,
    onLaunchExport: (String, String) -> Unit,
) {
    val form = draft.value
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val focus = LocalFocusManager.current
    val ime = WindowInsets.isImeVisible
    val revision = view.revision?.id
    val panels = remember(view) { view.displayPanels() }
    val fields = remember(view.snapshot, view.settings.revealHidden) { view.editableFields() }
    val label = board.editFieldLabel
    LaunchedEffect(label) {
        if (label != null) {
            val selected = fields.singleOrNull { it.label == label && it.path.first() == "meters" && it.path.last() == "value" }
            draft.value = form.copy(tab = 1, fieldId = selected?.id, raw = false)
            board.editFieldLabel = null
        }
    }
    val panelId = form.panelId.takeIf { form.tab == 0 }
    val fieldId = form.fieldId.takeIf { form.tab == 1 && !form.raw }
    val panel = panels.firstOrNull { it.id == panelId }
    val field = fields.firstOrNull { it.id == fieldId }
    val raw = form.tab == 1 && form.raw
    val source = when {
        raw -> form.state
        form.tab == 2 -> form.operations
        else -> null
    }
    val originalPanel = remember(panel, panelId, revision) {
        panelId?.let { panelInput(panel, revision) }
    }
    val edit = panelId?.let { form.panels[it] } ?: originalPanel
    val input = fieldId?.let(form.fields::get)
    val edited = input?.text ?: field?.value?.content.orEmpty()
    val currentArray = field?.array
    val changed = when {
        input != null && field != null -> input.original != field.value || input.array != currentArray
        edit != null -> edit.revision != revision
        source != null -> source.revision != revision
        else -> false
    }
    val section = "${form.tab}:${panelId ?: fieldId ?: raw}"
    val scroll = remember(section) { ScrollState(form.offsets[section] ?: 0) }
    val direct = fieldId != null || panelId != null || raw
    val editable = direct || form.tab == 2
    val busy = board.saving
    val dirty = when {
        fieldId != null -> input != null
        panelId != null -> panelId in form.panels
        else -> source != null
    }
    var validation by remember(section) { mutableStateOf<String?>(null) }
    var choosingImage by remember(section) { mutableStateOf(false) }
    var confirmDiscard by remember(section) { mutableStateOf(false) }
    val editorScope = rememberCoroutineScope()
    val rawText = remember(raw, revision) {
        if (raw) JsonInstantPretty.encodeToString(JsonObject.serializer(), view.snapshot.state) else ""
    }

    fun change(next: EditorDraft) {
        validation = null
        board.error = null
        draft.value = next
    }
    fun navigate(next: EditorDraft) {
        focus.clearFocus()
        change(next.copy(offsets = form.offsets + (section to scroll.value)))
    }
    fun clearCurrent(d: EditorDraft): EditorDraft = when {
        panelId != null -> d.copy(panels = d.panels - panelId, panelId = null)
        fieldId != null -> d.copy(fields = d.fields - fieldId, fieldId = null)
        raw -> d.copy(raw = false, state = null)
        else -> d.copy(operations = null)
    }
    fun back() {
        when {
            choosingImage -> choosingImage = false
            direct -> navigate(form.copy(panelId = null, fieldId = null, raw = false))
            else -> board.sheet = null
        }
    }
    fun updateField(value: String) {
        val selected = field ?: return
        val base = input ?: FieldDraft(selected.value, selected.array, selected.value.content)
        val next = if (value == base.original.content) form.fields - selected.id
        else form.fields + (selected.id to base.copy(text = value))
        change(form.copy(fields = next))
    }
    fun updateSource(text: String) {
        val updated = if (text == rawText) null else (source ?: SourceDraft(revision, "")).copy(text = text)
        change(if (raw) form.copy(state = updated) else form.copy(operations = updated))
    }
    fun commit(ops: List<BoardOp>, removed: Boolean = false) {
        focus.clearFocus()
        board.commitEdit(view, ops) { applied ->
            val latest = draft.value
            val unchanged = when {
                panelId != null -> latest.panels[panelId] == form.panels[panelId]
                fieldId != null -> latest.fields[fieldId] == form.fields[fieldId]
                raw -> latest.state == form.state
                else -> latest.operations == form.operations
            }
            if (editorScope.isActive && unchanged) {
                val samePage = latest.tab == form.tab && latest.panelId == form.panelId &&
                    latest.fieldId == form.fieldId && latest.raw == form.raw
                val saved = clearCurrent(latest)
                draft.value = if (samePage) saved else saved.copy(
                    panelId = latest.panelId, fieldId = latest.fieldId, raw = latest.raw,
                )
                if (samePage) board.sheet = null
            }
            toaster.show(
                context.getString(if (removed) R.string.board_form_removed else R.string.board_change_saved),
                action = ToastAction(context.getString(R.string.history_page_undo)) { board.undo(applied.id) },
            )
        }
    }
    fun invalid(e: Exception) {
        val offset = Regex("offset\\s+(\\d+)").find(e.message.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
        validation = if (offset == null) context.getString(R.string.board_form_invalid)
        else context.getString(R.string.board_form_invalid_position, offset + 1)
    }
    fun save() {
        try {
            when {
                field != null -> {
                    val value = when {
                        field.value.isString -> JsonPrimitive(edited)
                        field.value.booleanOrNull != null -> JsonPrimitive(edited.toBooleanStrict())
                        else -> {
                            val num = runCatching { JsonInstant.parseToJsonElement(edited.trim()) as? JsonPrimitive }.getOrNull()
                            if (num == null || num.isString || num.content.toBigDecimalOrNull() == null) {
                                validation = context.getString(R.string.board_form_number)
                                return
                            }
                            num
                        }
                    }
                    commit(listOf(BoardOp.StateSet(field.replace(view.snapshot.state, value))))
                }
                edit != null -> {
                    val content = panelSource(edit.content, edit.type, panel?.content)
                    val dock = panelSource(edit.dock, edit.type, panel?.dock)
                    val op = if (panel == null) {
                        BoardOp.PanelAdd(
                            id = "p" + Uuid.random().toString().take(8), title = edit.title,
                            type = edit.type, content = content, dock = dock.ifBlank { null },
                            index = null, pinned = edit.dockOnly, collapsed = false, background = edit.background,
                            bare = false, dockOnly = edit.dockOnly, tray = edit.tray, userLocked = edit.locked,
                        )
                    } else {
                        BoardOp.PanelSet(
                            id = panel.id, title = edit.title, type = edit.type, content = content, dock = dock,
                            background = edit.background, dockOnly = edit.dockOnly, tray = edit.tray, userLocked = edit.locked,
                        )
                    }
                    commit(listOf(op))
                }
                raw -> {
                    val state = JsonInstant.parseToJsonElement(source?.text ?: rawText) as JsonObject
                    commit(listOf(BoardOp.StateSet(state)))
                }
                else -> {
                    val ops = BoardOp.parseList(JsonInstant.parseToJsonElement(source?.text.orEmpty()))
                    if (ops.isEmpty()) validation = context.getString(R.string.board_lab_nothing_to_apply) else commit(ops)
                }
            }
        } catch (e: Exception) {
            invalid(e)
        }
    }

    BackHandler(enabled = (direct || choosingImage) && !ime && !busy, onBack = ::back)
    Column(
        Modifier.fillMaxWidth().imePadding().padding(horizontal = AppSpacing.sm, vertical = AppSpacing.xxs),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (direct || choosingImage) {
                IconButton(onClick = ::back, modifier = Modifier.size(40.dp)) {
                    Icon(HugeIcons.ArrowLeft01, stringResource(R.string.board_form_back))
                }
            }
            Text(
                when {
                    choosingImage -> stringResource(R.string.board_form_choose_image)
                    field != null -> field.label
                    panelId == NEW_PANEL -> stringResource(R.string.board_form_custom)
                    panelId != null -> stringResource(R.string.board_edit_panel)
                    raw -> stringResource(R.string.board_form_advanced)
                    else -> stringResource(R.string.board_edit)
                },
                style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (dirty && !draftFailed) {
                Text(stringResource(R.string.board_form_draft), style = MaterialTheme.typography.labelMedium)
            }
            IconButton(onClick = { board.sheet = null }, modifier = Modifier.size(40.dp)) {
                Icon(HugeIcons.Cancel01, stringResource(R.string.board_form_close))
            }
        }
        if (!direct && !choosingImage && !ime) {
            Choice(
                listOf(
                    0 to stringResource(R.string.board_edit_panels),
                    1 to stringResource(R.string.board_edit_state),
                    2 to stringResource(R.string.board_edit_ops),
                    3 to stringResource(R.string.board_edit_images),
                ), form.tab,
            ) { tab -> navigate(form.copy(tab = tab)) }
        }
        val missing = panelId != null && panelId != NEW_PANEL && panel == null || fieldId != null && field == null
        Column(
            Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(scroll).padding(vertical = AppSpacing.xs),
            verticalArrangement = Arrangement.spacedBy(AppSpacing.xs),
        ) {
            when {
                missing -> Text(stringResource(R.string.board_source_changed))
                choosingImage -> BoardImages(view) { name ->
                    updateField("asset:$name")
                    choosingImage = false
                }
                field != null -> {
                    val request = remember(field.id) { FocusRequester() }
                    if (!field.value.isString && field.value.booleanOrNull != null) {
                        CardGroup {
                            switchItem(edited.toBoolean(), { updateField(it.toString()) }) { Text(field.label) }
                        }
                    } else {
                        OutlinedTextField(
                            edited, ::updateField,
                            modifier = Modifier.fillMaxWidth().focusRequester(request),
                            label = { Text(field.label) },
                            suffix = field.max?.let { max -> { Text("/ $max") } },
                            singleLine = !field.value.isString,
                            maxLines = if (field.value.isString) 6 else 1,
                            keyboardOptions = KeyboardOptions(
                                keyboardType = if (field.value.isString) KeyboardType.Text else KeyboardType.Decimal,
                            ),
                        )
                        LaunchedEffect(field.id) { request.requestFocus() }
                        if (field.value.isString && (edited.startsWith("asset:") || field.path.last() in IMAGE_KEYS)) {
                            TextButton(onClick = { focus.clearFocus(); choosingImage = true }) {
                                Text(stringResource(R.string.board_form_choose_image))
                            }
                        }
                    }
                }
                edit != null && panelId != null -> PanelInputs(
                    panel, edit, view, onLaunchExport,
                    onError = ::invalid,
                ) { next ->
                    change(form.copy(panels = if (next == originalPanel) form.panels - panelId else form.panels + (panelId to next)))
                }
                form.tab == 0 -> PanelList(board, panels, form.panels.keys) { id -> navigate(form.copy(panelId = id)) }
                form.tab == 1 && !raw -> StateList(
                    fields, form.fields.keys, form.expanded,
                    onToggle = { key -> change(form.copy(expanded = form.expanded.let { if (key in it) it - key else it + key })) },
                    onSelect = { id -> navigate(form.copy(fieldId = id)) },
                    onRaw = { navigate(form.copy(raw = true)) },
                )
                form.tab == 3 -> BoardImages(view)
                else -> {
                    OutlinedTextField(
                        source?.text ?: rawText, ::updateSource,
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(if (raw) R.string.board_form_advanced else R.string.board_edit_ops_hint)) },
                        minLines = if (ime) 3 else 5, maxLines = 14,
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    )
                    if (form.tab == 2) {
                        val example = """[{"op":"state.merge","value":{"time":"23:47"}}]"""
                        SelectionContainer { Text(example, style = MaterialTheme.typography.bodySmall) }
                        if (source == null) {
                            TextButton(onClick = { updateSource(example) }) { Text(stringResource(R.string.board_form_sample)) }
                        }
                    }
                }
            }
            if (changed) {
                Text(
                    if (field != null) stringResource(R.string.board_form_current, field.value.content)
                    else stringResource(R.string.board_source_changed),
                    color = MaterialTheme.colorScheme.error,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs)) {
                    TextButton(onClick = { navigate(clearCurrent(form)) }) { Text(stringResource(R.string.board_form_use_latest)) }
                    if (!missing) {
                        TextButton(onClick = {
                            when {
                                field != null && input != null -> change(form.copy(
                                    fields = form.fields + (field.id to input.copy(original = field.value, array = field.array))
                                ))
                                panelId != null && edit != null -> change(form.copy(
                                    panels = form.panels + (panelId to edit.copy(revision = revision))
                                ))
                                source != null && raw -> change(form.copy(state = source.copy(revision = revision)))
                                source != null -> change(form.copy(operations = source.copy(revision = revision)))
                            }
                        }) { Text(stringResource(R.string.board_form_keep_mine)) }
                    }
                }
            }
        }
        val errorText = validation ?: board.error
        if (errorText != null) {
            SelectionContainer {
                Text(errorText, color = MaterialTheme.colorScheme.error, maxLines = 3,
                    overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
            }
        }
        if (editable && !choosingImage) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (panel != null && !dirty) {
                    TextButton(onClick = { commit(listOf(BoardOp.PanelRemove(panel.id)), removed = true) }, enabled = !busy) {
                        Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                    }
                } else if (dirty) {
                    TextButton(onClick = { confirmDiscard = true }, enabled = !busy) {
                        Text(stringResource(R.string.workspace_editor_discard))
                    }
                }
                Spacer(Modifier.weight(1f))
                if (ime) {
                    IconButton(onClick = { focus.clearFocus() }, modifier = Modifier.size(40.dp)) {
                        Icon(HugeIcons.ArrowDown01, stringResource(R.string.board_form_hide_keyboard))
                    }
                }
                Button(
                    onClick = {
                        when {
                            changed || missing -> validation = context.getString(R.string.board_form_changed)
                            !dirty -> validation = context.getString(R.string.board_lab_nothing_to_apply)
                            else -> save()
                        }
                    },
                    enabled = !busy,
                ) {
                    Text(stringResource(if (busy) R.string.board_label_saving else R.string.common_save))
                }
            }
        }
    }
    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text(stringResource(R.string.workspace_device_files_discard_changes)) },
            confirmButton = {
                TextButton(onClick = { confirmDiscard = false; navigate(clearCurrent(form)) }) {
                    Text(stringResource(R.string.board_label_map_discard), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDiscard = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

private val IMAGE_KEYS = setOf("image", "banner", "photo", "avatar", "src", "portrait", "cover")

@Composable
private fun StateList(
    fields: List<StateField>,
    drafts: Set<String>,
    expanded: Set<String>,
    onToggle: (String) -> Unit,
    onSelect: (String) -> Unit,
    onRaw: () -> Unit,
) {
    val names = mapOf(
        "time" to stringResource(R.string.board_form_time),
        "weather" to stringResource(R.string.board_form_weather),
        "location" to stringResource(R.string.board_form_location),
        "inventory" to stringResource(R.string.board_form_inventory),
        "meters" to stringResource(R.string.board_form_meters),
        "_entities" to stringResource(R.string.board_form_entities),
    )
    val groups = remember(fields) {
        fields.groupBy { field ->
            when {
                field.path.size == 1 -> ""
                field.path.first() == "meters" && field.path.last() == "value" -> ""
                else -> field.path.first()
            }
        }
    }
    if (fields.isEmpty()) Text(stringResource(R.string.board_form_no_data))
    groups.forEach { (name, group) ->
        if (name.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().clickable { onToggle(name) }.heightIn(min = 42.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val heading = names[name] ?: if (name.startsWith("_")) stringResource(R.string.board_form_more) else name
                Text(heading, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                if (group.any { it.id in drafts }) Text(stringResource(R.string.board_form_draft))
                Text(if (name in expanded) "  −" else "  +", style = MaterialTheme.typography.titleMedium)
            }
        }
        if (name.isEmpty() || name in expanded) {
            group.forEach { field ->
                Row(
                    Modifier.fillMaxWidth().clickable { onSelect(field.id) }.heightIn(min = 42.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs),
                ) {
                    Text(
                        names[field.label] ?: field.label,
                        Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (field.id in drafts) Text(
                        stringResource(R.string.board_form_draft),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        field.value.content + (field.max?.let { " / $it" } ?: ""),
                        modifier = Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        HorizontalDivider()
    }
    TextButton(onClick = onRaw) { Text(stringResource(R.string.board_form_advanced)) }
}

@Composable
private fun PanelList(
    board: ChatBoard,
    panels: List<DisplayPanel>,
    drafts: Set<String>,
    onOpen: (String) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { board.sheet = BoardSheet.CATALOG }) {
            Icon(HugeIcons.Add01, null, Modifier.size(18.dp))
            Text(stringResource(R.string.board_add_panel))
        }
        Spacer(Modifier.weight(1f))
        TextButton(onClick = { onOpen(NEW_PANEL) }) {
            Text(stringResource(R.string.board_form_custom))
            if (NEW_PANEL in drafts) Text(" · " + stringResource(R.string.board_form_draft))
        }
    }
    val latest by rememberUpdatedState(panels)
    val moveUp = stringResource(R.string.assistive_move_up)
    val moveDown = stringResource(R.string.assistive_move_down)
    fun move(from: Int, to: Int) {
        val ids = latest.map { it.id }.toMutableList()
        ids.add(to, ids.removeAt(from))
        board.updateLayout { it.copy(order = ids) }
    }
    ReorderableColumn(list = panels, onSettle = ::move) { index, panel, _ ->
        key(panel.id) {
            ReorderableItem {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        HugeIcons.DragDropVertical, stringResource(R.string.board_form_move),
                        modifier = Modifier.size(40.dp).draggableHandle().padding(10.dp).semantics {
                            customActions = buildList {
                                if (index > 0) add(CustomAccessibilityAction(moveUp) { move(index, index - 1); true })
                                if (index < panels.lastIndex) add(CustomAccessibilityAction(moveDown) { move(index, index + 1); true })
                            }
                        },
                    )
                    Row(
                        Modifier.weight(1f).clickable { onOpen(panel.id) }.heightIn(min = 44.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            panel.title.ifBlank { panel.id }, Modifier.weight(1f),
                            style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            stringResource(when {
                                panel.id in drafts -> R.string.board_form_draft
                                panel.dockOnly -> R.string.board_detent_dock
                                panel.tray -> R.string.board_detent_tray
                                panel.type == BoardPanelType.FREE -> R.string.board_badge_free
                                else -> R.string.board_badge_component
                            }),
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(
                        onClick = {
                            board.updateLayout { layout ->
                                layout.copy(pinned = layout.pinned + (panel.id to !(layout.pinned[panel.id] ?: panel.pinned)))
                            }
                        },
                        modifier = Modifier.size(40.dp),
                    ) {
                        Icon(
                            if (panel.pinned) HugeIcons.PinOff else HugeIcons.Pin,
                            stringResource(if (panel.pinned) R.string.board_form_unpin else R.string.board_pin),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PanelInputs(
    panel: DisplayPanel?,
    edit: PanelForm,
    view: BoardView,
    onLaunchExport: (String, String) -> Unit,
    onError: (Exception) -> Unit,
    update: (PanelForm) -> Unit,
) {
    var sourceOpen by remember(panel?.id) {
        mutableStateOf(panel == null || edit.content != panelInput(panel, edit.revision).content)
    }
    OutlinedTextField(
        edit.title, { update(edit.copy(title = it)) },
        label = { Text(stringResource(R.string.board_panel_title)) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
    )
    CardGroup {
        switchItem(edit.dockOnly, { update(edit.copy(dockOnly = it)) }) { Text(stringResource(R.string.board_panel_dock_only)) }
        switchItem(edit.tray, { update(edit.copy(tray = it)) }) { Text(stringResource(R.string.board_panel_tray)) }
        switchItem(edit.background, { update(edit.copy(background = it)) }) { Text(stringResource(R.string.board_form_show_background)) }
        switchItem(edit.locked, { update(edit.copy(locked = it)) }) { Text(stringResource(R.string.board_panel_user_locked)) }
    }
    val terrainLocked = remember(panel, view.snapshot, view.blobs) {
        view.snapshot.panels.firstOrNull { it.id == panel?.id }?.let { BoardMap.hasTerrainLockedMap(it, view.blobs::get) } == true
    }
    if (terrainLocked) {
        Text(stringResource(R.string.board_panel_terrain_locked_hint), style = MaterialTheme.typography.bodySmall)
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { sourceOpen = !sourceOpen }) {
            Text(stringResource(if (sourceOpen) R.string.board_form_minimize else R.string.board_form_source))
        }
        if (panel != null) {
            TextButton(onClick = {
                try {
                    val json = BoardPackCodec.exportPanel(
                        panelId = panel.id, title = edit.title.ifBlank { panel.id }, type = edit.type,
                        content = panelSource(edit.content, edit.type, panel.content),
                        dock = panelSource(edit.dock, edit.type, panel.dock).ifBlank { null },
                        pinned = panel.pinned, collapsed = panel.collapsed, background = edit.background,
                        bare = panel.bare, dockOnly = edit.dockOnly, tray = edit.tray,
                    )
                    onLaunchExport(safeExportFileName(edit.title.ifBlank { panel.id }), json)
                } catch (e: Exception) {
                    onError(e)
                }
            }) { Text(stringResource(R.string.board_export_panel_preset)) }
        }
    }
    if (sourceOpen) {
        Choice(
            listOf(
                BoardPanelType.COMPONENT to stringResource(R.string.board_badge_component),
                BoardPanelType.FREE to stringResource(R.string.board_badge_free),
            ), edit.type,
        ) { update(edit.copy(type = it)) }
        OutlinedTextField(
            edit.content, { update(edit.copy(content = it)) },
            label = { Text(stringResource(R.string.board_panel_content)) }, modifier = Modifier.fillMaxWidth(),
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            minLines = 4, maxLines = 12,
        )
        OutlinedTextField(
            edit.dock, { update(edit.copy(dock = it)) },
            label = { Text(stringResource(R.string.board_panel_dock)) }, modifier = Modifier.fillMaxWidth(),
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            minLines = 2, maxLines = 8,
        )
    }
}

@Composable
private fun BoardImages(view: BoardView, onPick: ((String) -> Unit)? = null) {
    val boardId = view.board.id
    val visible = remember(view.snapshot, view.settings.revealHidden, onPick != null) {
        when {
            onPick == null -> null
            view.settings.revealHidden -> BoardReachableAssets.collectReferencedAssetNames(view.snapshot, view.blobs, true)
            else -> BoardPlayerView(view.snapshot, view.blobs).let {
                BoardReachableAssets.collectReferencedAssetNames(it.snapshot, it.blobs, false)
            }
        }
    }
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val repository: BoardRepository = koinInject()
    val scope = rememberCoroutineScope()
    var version by remember { mutableIntStateOf(0) }
    val files by produceState<List<File>?>(null, boardId, version) {
        value = withContext(Dispatchers.IO) { repository.listAssets(boardId) }
    }
    val images = files?.filter { visible == null || it.name in visible }
    var removing by remember { mutableStateOf<File?>(null) }
    val failed = stringResource(R.string.board_images_failed)
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) { encodeBoardImage(context, uri) }
                if (bytes == null) toaster.show(failed, type = ToastType.Error)
                else {
                    val name = repository.addAsset(boardId, "webp", bytes)
                    version++
                    onPick?.invoke(name)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                toaster.show(failed, type = ToastType.Error)
            }
        }
    }
    TextButton(onClick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) {
        Icon(HugeIcons.Add01, null)
        Text(stringResource(R.string.board_images_add))
    }
    if (images?.isEmpty() == true) Text(stringResource(R.string.board_images_empty))
    else if (onPick == null && images != null) Text(stringResource(R.string.board_form_image_copy))
    images.orEmpty().forEach { file ->
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).clickable {
                    if (onPick != null) onPick(file.name)
                    else {
                        context.writeClipboardText("asset:${file.name}")
                        toaster.show(context.getString(R.string.copied), type = ToastType.Success)
                    }
                }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AsyncImage(
                    model = file, contentDescription = null, contentScale = ContentScale.Crop,
                    modifier = Modifier.size(48.dp),
                )
                SelectionContainer { Text(file.name, style = MaterialTheme.typography.bodyMedium) }
            }
            if (onPick == null) {
                IconButton(onClick = { removing = file }, modifier = Modifier.size(42.dp)) {
                    Icon(HugeIcons.Delete02, contentDescription = stringResource(R.string.delete))
                }
            }
        }
    }
    removing?.let { file ->
        val used by produceState<Boolean?>(null, file) {
            value = withContext(Dispatchers.IO) { repository.referencesAsset(boardId, file.name) }
        }
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text(stringResource(R.string.board_form_remove_image)) },
            text = {
                Column {
                    Text(file.name, style = MaterialTheme.typography.titleSmall)
                    if (used == true) Text(stringResource(R.string.board_form_image_used))
                    Text(stringResource(R.string.board_form_image_history))
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        if (!repository.deleteAsset(boardId, file.name)) {
                            toaster.show(context.getString(R.string.board_save_failed), type = ToastType.Error)
                        }
                        removing = null
                        version++
                    }
                }, enabled = used != null) {
                    Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { removing = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}
