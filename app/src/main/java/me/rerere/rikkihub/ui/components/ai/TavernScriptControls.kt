package me.rerere.rikkihub.ui.components.ai

import android.provider.OpenableColumns
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceFolderImporter
import me.rerere.workspace.WorkspaceImportNode
import android.view.ViewGroup
import android.content.MutableContextWrapper
import android.webkit.WebView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.uuid.Uuid
import me.rerere.rikkihub.data.repository.CharacterRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.hooks.rememberSharedPreferenceBoolean
import me.rerere.rikkihub.ui.hooks.rememberSharedPreferenceString
import me.rerere.rikkihub.data.ai.tavern.*
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.character.PresetPorting
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.tavern.core.writeTavernJson
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.service.TavernChat
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.Switch
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.hooks.ChatInputState
import me.rerere.rikkihub.utils.getActivity
import org.koin.compose.koinInject

@Composable
internal fun TavernScriptControls(assistant: Assistant, conversation: Conversation, input: ChatInputState) {
    val service = koinInject<ChatService>()
    val settings = LocalSettings.current
    var runtime by remember(conversation.id, assistant.id) { mutableStateOf<TavernChat?>(null) }
    var opened by rememberSaveable(conversation.id, assistant.id) { mutableStateOf(false) }
    val tree = assistant.promptPreset.helperScripts
    var restart by remember { mutableIntStateOf(0) }
    var unavailable by remember { mutableStateOf(false) }
    val sources = settings.tavern.scriptSources
    val repository = koinInject<CharacterRepository>()
    val cardRevision = if (assistant.tavernMode && "character:${conversation.characterId}" in sources) {
        val cards by remember(repository) { repository.observeSummaries() }.collectAsStateWithLifecycle(initialValue = emptyList())
        cards.firstOrNull { it.id == conversation.characterId }?.revision
    } else null
    val bindings = remember(settings.lorebooks, sources) {
        settings.lorebooks.filter { "worldbook:${it.id}" in sources }.map { it.id to it.bindingScripts() }
    }
    LaunchedEffect(conversation.id, assistant.id, conversation.characterId, conversation.lorebookIds, assistant.lorebookIds,
        cardRevision, assistant.tavernMode,
        assistant.tavernScriptsEnabled, tree, settings.tavern.globalScripts, sources, bindings, restart) {
        runtime = service.getTavernChat(conversation.id)
        unavailable = runtime == null && assistant.tavernMode &&
            (assistant.tavernScriptsEnabled && tree.scriptItems().any { it.runnable } ||
                settings.tavern.globalScripts.scriptItems().any { it.runnable })
    }
    val current = runtime
    if (current == null || !assistant.tavernMode) {
        val context = LocalContext.current.applicationContext
        val reading = rememberCoroutineScope()
        val drafts = remember(current, conversation.id, assistant.id, conversation.generation) {
            TavernScriptEdits(context, reading, "${assistant.id}-${conversation.id}-${conversation.generation}")
        }
        HeldScriptEdits(drafts)
        if (unavailable) TextButton(onClick = { restart++ }) {
            Text(stringResource(R.string.tavern_scripts) + " · " + stringResource(R.string.chat_page_voice_retry))
        }
        return
    }
    val page = current.page
    val activity = LocalContext.current.getActivity()
    val buttonChanged = stringResource(R.string.tavern_button_changed)
    DisposableEffect(page) {
        onDispose {
            if (activity?.isChangingConfigurations != true && !page.closed) page.leave(null)
        }
    }
    val buttons by page.buttons.collectAsStateWithLifecycle()
    val surface by page.hasSurface.collectAsStateWithLifecycle()
    val lastProblem by page.problem.collectAsStateWithLifecycle()
    val pending by page.pending.collectAsStateWithLifecycle()
    val review by page.review.collectAsStateWithLifecycle()
    @Composable
    fun sourceName(source: String) = when (source) {
        "preset" -> stringResource(R.string.tavern_script_preset)
        "global" -> stringResource(R.string.tavern_script_global)
        "character" -> stringResource(R.string.tavern_script_character_card)
        else -> settings.lorebooks.find { "worldbook:${it.id}" == source }?.name
            ?: stringResource(R.string.prompt_page_lorebook_tab)
    }
    val activeIssue by page.scriptIssue.collectAsStateWithLifecycle()
    val issue = activeIssue.takeIf { pending == null && lastProblem == null && review == null }
    val uncertain = issue?.get("uncertain") == JsonPrimitive(true)
    val retryLabel = stringResource(if (uncertain) R.string.tavern_run_again else R.string.chat_page_voice_retry)
    val problem = lastProblem.takeIf { review == null } ?: issue?.let {
        listOfNotNull(sourceName(it.getValue("source").jsonPrimitive.content),
            it["location"]?.jsonPrimitive?.content, it["name"]?.jsonPrimitive?.content,
            when {
                "pendingKey" in it -> stringResource(R.string.tavern_pending_startup)
                uncertain -> stringResource(R.string.tavern_uncertain_startup)
                else -> it["error"]?.jsonPrimitive?.content
            }).joinToString(" · ")
    }
    val notice by page.notice.collectAsStateWithLifecycle()
    val jobs by current.extraGenerations.collectAsStateWithLifecycle()
    val followups by page.followups.collectAsStateWithLifecycle()
    val insertion by current.textToInsert.collectAsStateWithLifecycle()
    LaunchedEffect(current,insertion) {
        insertion?.let { text ->
            input.textContent.edit {
                val start = selection.min
                replace(start,selection.max,text)
                selection = TextRange(start + text.length)
            }
            current.textToInsert.value = null
        }
    }
    val scope = rememberCoroutineScope()
    var collapsed by key(assistant.id) { rememberSharedPreferenceBoolean("tavern-collapse:${assistant.id}") }
    var pinnedData by key(assistant.id) { rememberSharedPreferenceString("tavern-pins:${assistant.id}") }
    val pinned = remember(pinnedData) {
        pinnedData?.let { Json.parseToJsonElement(it).jsonArray.map { value -> value.jsonPrimitive.content } }.orEmpty()
    }
    fun pinKey(button: JsonObject): String = buildJsonArray {
        val source = button.getValue("source").jsonPrimitive.content
        add(if (source == "character") "character:${conversation.characterId}" else source)
        add(button["identity"] ?: button.getValue("origin_key"))
        add(button.getValue("button_name"))
    }.toString()
    val ordered = remember(buttons, pinned, conversation.characterId) {
        buttons.map { it.jsonObject }.sortedBy {
            if (it["unpinnable"] == JsonPrimitive(true)) Int.MAX_VALUE
            else pinned.indexOf(pinKey(it)).takeIf { pos -> pos >= 0 } ?: Int.MAX_VALUE
        }
    }
    var panelAvailable by remember(current) { mutableStateOf(false) }
    var manage by rememberSaveable { mutableStateOf(false) }
    fun perform(block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                page.problem.value = failure.message
            }
        }
    }
    fun retry() {
        if (page.closed) {
            runtime = null
            restart++
        } else perform { page.retry(issue) }
    }
    val presetEdit by current.presetReceipt.collectAsStateWithLifecycle()
    var responding by remember(current) { mutableStateOf<String?>(null) }
    @Composable
    fun PresetReceipt() {
        val value = presetEdit ?: return
        val id = value.getValue("id").jsonPrimitive.content
        val conflict = value["conflict"] == JsonPrimitive(true)
        val title = when {
            conflict -> R.string.tavern_preset_conflict
            value["saved"] == JsonPrimitive(true) -> R.string.tavern_preset_saved
            else -> R.string.tavern_preset_current
        }
        val was = value["before"]?.jsonPrimitive?.content
        val latest = value["now"]?.jsonPrimitive?.content
        val result = value["after"]?.jsonPrimitive?.content
        fun decide(choice: String) {
            if (responding == id) return
            responding = id
            val previous = notice
            perform {
                try {
                    current.handlePresetReceipt(id, choice)
                    if (choice != "keep-preset") page.notice.compareAndSet(previous, null)
                } finally {
                    if (responding == id) responding = null
                }
            }
        }
        val change = if (conflict && latest != null) " · $latest → $was" else if (!conflict && was != null) " · $was → $result" else ""
        Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(title) + change, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            TextButton(enabled = responding != id, onClick = { decide(if (conflict) "restore-preset" else "undo-preset") }) {
                Text(stringResource(when {
                    responding == id -> R.string.board_updating
                    conflict -> R.string.tavern_restore_previous
                    else -> R.string.qubagu_mark_undo
                }))
            }
            TextButton(enabled = responding != id, onClick = { decide("keep-preset") }) {
                Text(stringResource(if (conflict) R.string.tavern_keep_current else R.string.chat_page_compress_hide))
            }
        }
    }
    if (!opened) PresetReceipt()
    val targetReview = review?.takeIf { "destination" in it }
    if (!opened && targetReview != null) DestinationChoice(targetReview, page)
    review?.takeIf { targetReview == null }?.let { prompt ->
        val id = prompt.getValue("id").jsonPrimitive.content
        val script = prompt["script"]?.jsonPrimitive?.contentOrNull ?: stringResource(R.string.tavern_scripts)
        var showText by rememberSaveable(id) { mutableStateOf(false) }
        val changes by page.reviewEdits.collectAsStateWithLifecycle()
        val segments = prompt.getValue("items").jsonArray
        val paused = prompt["paused"] == JsonPrimitive(true)
        val model = prompt["model"]?.jsonPrimitive?.contentOrNull.orEmpty()
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
            Text(stringResource(R.string.tavern_script_extra_text, script), style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(R.string.tavern_review_recipient, model, segments.size), style = MaterialTheme.typography.bodySmall)
            if (showText) LazyColumn(Modifier.heightIn(max = 164.dp)) {
                items(segments.toList()) { item ->
                    val row = item.jsonObject
                    val index = row.getValue("index").jsonPrimitive.content
                    val field = row.getValue("editId").jsonPrimitive.content
                    Text(stringResource(R.string.tavern_review_message, index.toInt() + 1), style = MaterialTheme.typography.labelSmall)
                    OutlinedTextField(
                        value = changes[field] ?: row.getValue("text").jsonPrimitive.content,
                        onValueChange = { text ->
                            if (page.review.value?.get("id") == prompt["id"]) {
                                page.reviewEdits.value = page.reviewEdits.value + (field to text)
                            }
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(max = 140.dp),
                    )
                }
            }
            FlowRow(Modifier.fillMaxWidth()) {
                TextButton(onClick = { page.answerReview(id, "cancel") }) { Text(stringResource(R.string.cancel)) }
                TextButton(onClick = { showText = !showText }) {
                    Text(stringResource(if (showText) R.string.chain_of_thought_collapse else R.string.tavern_script_show_text))
                }
                TextButton(onClick = {
                    page.answerReview(id, "continue", JsonObject(changes.mapValues { JsonPrimitive(it.value) }))
                }) { Text(stringResource(R.string.chat_page_queue_resume)) }
                if (!paused) TextButton(onClick = { page.answerReview(id, "retry") }) {
                    Text(stringResource(R.string.chat_page_voice_retry))
                }
                TextButton(onClick = { perform { current.pauseReviewedScript(id, !paused) } }) {
                    Text(stringResource(if (paused) R.string.tavern_review_restore else R.string.tavern_review_pause))
                }
            }
        }
    }
    followups?.let { token ->
        TextButton(onClick = { page.preventFollowups(token) }) {
            Text(stringResource(R.string.tavern_no_followups))
        }
    }
    if (buttons.isNotEmpty() || jobs.isNotEmpty() || problem != null || notice != null || pending != null || panelAvailable || surface) {
        var showAll by remember(current) { mutableStateOf(false) }
        val failedLabel = stringResource(R.string.tavern_script_load_error)
        fun label(button: JsonObject): String {
            val name = button.getValue("button_name").jsonPrimitive.content
            return if (button["unavailable"] == JsonPrimitive(true)) "$name · $failedLabel" else name
        }
        fun press(button: JsonObject) {
            showAll = false
            perform {
                val result = page.call("button", button.getValue("button_id")).jsonObject
                if (result["changed"] == JsonPrimitive(true)) page.notice.value = buttonChanged
                if (result["visible"] == JsonPrimitive(true)) {
                    panelAvailable = true
                    opened = true
                }
            }
        }
        if (buttons.isNotEmpty() && !collapsed) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).horizontalScroll(rememberScrollState())) {
                    for (button in ordered) {
                        key(button["button_id"]) {
                            TextButton(onClick = { press(button) }) {
                                Text(label(button), maxLines = 1,
                                    modifier = Modifier.widthIn(max = 220.dp), overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
                Box {
                    TextButton(onClick = { showAll = true }) {
                        Text(stringResource(R.string.tavern_script_all))
                    }
                    DropdownMenu(expanded = showAll, onDismissRequest = { showAll = false }) {
                        followups?.let { token ->
                            DropdownMenuItem(text = { Text(stringResource(R.string.tavern_no_followups)) },
                                onClick = { showAll = false; page.preventFollowups(token) })
                        }
                        for (button in ordered) {
                            val source = button["source"]?.jsonPrimitive?.content.orEmpty()
                            val title = sourceName(source)
                            val name = button["script_name"]?.jsonPrimitive?.content.orEmpty()
                            val repeated = ordered.any { other -> other !== button &&
                                other["source"] == button["source"] && other["script_name"] == button["script_name"] &&
                                other["button_name"] == button["button_name"] }
                            val location = button["location"]?.jsonPrimitive?.content?.takeIf { repeated || "/" in it }
                            key(button["button_id"]) {
                                DropdownMenuItem(text = {
                                    Column {
                                        Text(label(button))
                                        Text(listOfNotNull(title, location, name).joinToString(" · "),
                                            style = MaterialTheme.typography.bodySmall)
                                    }
                                }, trailingIcon = {
                                    if (button["unpinnable"] == JsonPrimitive(true)) return@DropdownMenuItem
                                    val id = pinKey(button)
                                    val fixed = id in pinned
                                    TextButton(onClick = {
                                        val next = if (fixed) pinned - id else listOf(id) + pinned
                                        pinnedData = JsonArray(next.map { JsonPrimitive(it) }).toString()
                                    }) {
                                        Text(stringResource(if (fixed) R.string.history_page_unpin else R.string.history_page_pin))
                                    }
                                }, onClick = { press(button) })
                            }
                        }
                        if (surface) DropdownMenuItem(text = { Text(stringResource(R.string.tavern_script_material)) },
                            onClick = { showAll = false; opened = true })
                        DropdownMenuItem(text = { Text(stringResource(R.string.tavern_scripts)) },
                            onClick = { showAll = false; manage = true })
                        DropdownMenuItem(text = {
                            Text(stringResource(R.string.prompt_layout_collapse))
                        }, onClick = { showAll = false; collapsed = true })
                    }
                }
            }
        } else if (surface && !opened && !collapsed) TextButton(onClick = { opened = true }) {
            Text(stringResource(R.string.tavern_script_material))
        }
        if (jobs.isNotEmpty() || problem != null || notice != null || pending != null) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                for ((index, task) in jobs.entries.withIndex()) key(task.key) {
                    val label = task.value.ifBlank { stringResource(R.string.tavern_script_generation) }
                    val number = if (jobs.size > 1) " ${index+1}" else ""
                    TextButton(onClick = { current.stopExtra(task.key) }) {
                        Text(label + number + " · " + stringResource(R.string.stop))
                    }
                }
                val status = if (pending != null) stringResource(R.string.tavern_script_not_saved) else problem ?: notice
                if (status != null) {
                    SelectionContainer {
                        Text(status, modifier = Modifier.widthIn(max = 220.dp).heightIn(max = 96.dp)
                            .verticalScroll(rememberScrollState()).padding(horizontal = 8.dp))
                    }
                    if (problem != null || pending != null) TextButton(onClick = ::retry) {
                        Text(retryLabel)
                    }
                    TextButton(onClick = {
                        when {
                            pending != null -> page.pending.compareAndSet(pending, null)
                            issue != null -> page.scriptIssue.compareAndSet(issue, null)
                            lastProblem != null -> page.problem.compareAndSet(lastProblem, null)
                            else -> page.notice.compareAndSet(notice, null)
                        }
                    }) {
                        Text(stringResource(R.string.chat_page_compress_hide))
                    }
                }
            }
        }
    }
    HeldScriptEdits(page.edits)
    if (manage) TavernScriptSheet(assistant, { manage = false }, conversation.id)
    if (opened) {
        ModalBottomSheet(
            onDismissRequest = { opened = false },
            sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
            sheetGesturesEnabled = false,
            dragHandle = null,
        ) {
            val status = if (pending != null) stringResource(R.string.tavern_script_not_saved) else problem ?: notice
            var showStatus by remember(status) { mutableStateOf(false) }
            if (status != null && showStatus) AlertDialog(
                onDismissRequest = { showStatus = false },
                title = { Text(stringResource(R.string.tavern_scripts)) },
                text = {
                    SelectionContainer {
                        Text(status, Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()))
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showStatus = false }) { Text(stringResource(R.string.back)) }
                },
            )
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (status != null) {
                    Text(status, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).clickable { showStatus = true }.padding(12.dp))
                } else if (jobs.isEmpty()) {
                    Text(stringResource(R.string.tavern_scripts), Modifier.weight(1f).padding(start = 16.dp))
                }
                if (jobs.isNotEmpty()) Row(Modifier.weight(2f).horizontalScroll(rememberScrollState())) {
                    for ((index, task) in jobs.entries.withIndex()) key(task.key) {
                        val label = task.value.ifBlank { stringResource(R.string.tavern_script_generation) }
                        val number = if (jobs.size > 1) " ${index + 1}" else ""
                        TextButton(onClick = { current.stopExtra(task.key) }) {
                            Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 112.dp))
                            Text(number + " · " + stringResource(R.string.stop))
                        }
                    }
                }
                if (problem != null || pending != null) TextButton(onClick = ::retry) {
                    Text(retryLabel)
                }
                TextButton(onClick = { opened=false;page.notice.value=null }) { Text(stringResource(R.string.back)) }
            }
            PresetReceipt()
            if (targetReview != null) DestinationChoice(targetReview, page)
            page.view?.let { TavernPanel(it, Modifier.fillMaxWidth().fillMaxHeight(.86f).imePadding()) }
        }
    }
}

@Composable
private fun DestinationChoice(review: JsonObject, page: TavernScriptPage) {
    val id = review.getValue("id").jsonPrimitive.content
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        Text(stringResource(R.string.tavern_request_destination,
            review.getValue("original").jsonPrimitive.content, review.getValue("destination").jsonPrimitive.content))
        FlowRow {
            TextButton(onClick = { page.answerReview(id, "cancel") }) { Text(stringResource(R.string.cancel)) }
            TextButton(onClick = { page.answerReview(id, "original") }) { Text(stringResource(R.string.tavern_keep_target)) }
            TextButton(onClick = { page.answerReview(id, "continue") }) { Text(stringResource(R.string.tavern_use_target)) }
        }
    }
}

@Composable
internal fun TavernPanel(view: WebView, modifier: Modifier) {
    key(view) {
        AndroidView(
            factory = { context ->
                (view.parent as? ViewGroup)?.removeView(view)
                // Native form controls need the current window only while the panel is attached.
                (view.context as MutableContextWrapper).baseContext = context
                view
            },
            modifier = modifier,
            onRelease = { web ->
                (web.context as MutableContextWrapper).baseContext = web.context.applicationContext
            },
        )
    }
}

@Composable
internal fun TavernScriptSettings(assistant: Assistant) {
    var show by rememberSaveable(assistant.id) { mutableStateOf(false) }
    val scripts = assistant.promptPreset.helperScripts
    val rows = remember(scripts) { scripts.scriptItems().filterNot { it.folder } }
    TextButton(onClick={show=true},modifier=Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.tavern_scripts))
        Spacer(Modifier.weight(1f))
        if(rows.isNotEmpty())Text(stringResource(R.string.tavern_script_count,if(assistant.tavernScriptsEnabled)rows.count { it.runnable } else 0,rows.size))
    }
    if (show) TavernScriptSheet(assistant, { show = false })
}


private class ScriptEditor : ViewModel() {
    data class Draft(
        val key: String,
        val item: ScriptItem?,
        val before: JsonArray,
        val text: String,
        val operation: Uuid = Uuid.random(),
    )
    val drafts = mutableStateMapOf<String, Draft>()
    var editing by mutableStateOf<String?>(null)
    var source by mutableStateOf("preset")
    var query by mutableStateOf("")
    var onlyEnabled by mutableStateOf(false)
    var selectedOnly by mutableStateOf(false)
    var selecting by mutableStateOf(false)
    var selected by mutableStateOf(emptySet<String>())
    var export: JsonElement? = null
    var pickingFrom: ScriptSource? = null
    class Document(val node: WorkspaceImportNode, val path: List<ImportedFolder>) {
        val name get() = node.displayName ?: node.stableId.substringAfterLast('/')
        val label get() = (path.mapNotNull { it.name } + name).joinToString("/")
    }
    val failed = mutableStateMapOf<String, List<Document>>()
    val undo = mutableStateMapOf<String, Pair<JsonArray, JsonArray>>()
    val status = mutableStateMapOf<String, String>()
    val saving = mutableStateMapOf<String, Uuid>()
    val queue = Mutex()
    var version by mutableIntStateOf(0)

    fun run(origin: String, block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                status.remove(origin)
                block()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                status[origin] = failure.message ?: failure.javaClass.simpleName
            }
        }
    }
}

@Composable
internal fun TavernScriptSheet(assistant: Assistant?, onDismiss: () -> Unit, conversationId: Uuid? = null) {
    val context = LocalContext.current.applicationContext
    val store = koinInject<SettingsStore>()
    val characters = koinInject<CharacterRepository>()
    val editor = viewModel(key = "script-editor:${assistant?.id ?: "global"}") { ScriptEditor() }
    val live by store.settingsFlow.collectAsStateWithLifecycle()
    val owner = assistant?.let { selected -> live.assistants.firstOrNull { it.id == selected.id } ?: return }
    val summaries = if (owner == null) emptyList() else remember(characters) { characters.observeSummaries() }
        .collectAsStateWithLifecycle(initialValue = emptyList()).value
    val origin = if (owner == null) "global" else editor.source
    val source = remember(owner?.id, origin) { ScriptSource(owner?.id, origin) }
    val sources = if (owner == null) mapOf("global" to stringResource(R.string.tavern_global_scripts)) else buildMap {
        put("preset", stringResource(R.string.tavern_script_preset))
        put("global", stringResource(R.string.tavern_script_global))
        val character = stringResource(R.string.tavern_script_character_card)
        val world = stringResource(R.string.prompt_page_lorebook_tab)
        summaries.forEach { put("character:${it.id}", "$character · ${it.name}") }
        live.lorebooks.forEach { put("worldbook:${it.id}", "$world · ${it.name}") }
    }
    val cardRevision = summaries.firstOrNull { "character:${it.id}" == origin }?.revision
    var card by remember(source) { mutableStateOf<JsonArray?>(null) }
    LaunchedEffect(source, cardRevision, editor.version) {
        if (origin.startsWith("character:")) {
            try {
                card = source.read(live, characters)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                editor.status[origin] = e.message.orEmpty()
            }
        }
    }
    val rows = when (origin) {
        "preset" -> checkNotNull(owner).promptPreset.helperScripts
        "global" -> live.tavern.globalScripts
        else -> if (origin.startsWith("character:")) card else
            live.lorebooks.firstOrNull { "worldbook:${it.id}" == origin }?.bindingScripts()
    }
    val scripts = rows ?: emptyScripts
    val items = remember(scripts) { scripts.scriptItems() }
    val activePage = if (owner != null && conversationId != null)
        koinInject<ChatService>().currentTavernChat(conversationId, owner.id)?.page else null
    val buttonStatus = activePage?.buttonStatus?.collectAsStateWithLifecycle()?.value
    var chooseSource by remember { mutableStateOf(false) }
    val draft = editor.editing?.let(editor.drafts::get)
    val repairing = draft?.item?.let { it.raw["type"] != JsonPrimitive("script") } == true
    val conflict = stringResource(R.string.tavern_script_conflict)
    fun open(item: ScriptItem?) {
        val key = origin + "/" + (item?.identity ?: "new")
        editor.drafts.getOrPut(key) {
            ScriptEditor.Draft(key, item, scripts, (item?.raw?.get("content") as? JsonPrimitive)?.contentOrNull.orEmpty())
        }
        editor.editing = key
    }
    fun leave() {
        when {
            draft != null -> editor.editing = null
            editor.selecting -> {
                editor.selecting = false
                editor.selectedOnly = false
                editor.selected = emptySet()
            }
            else -> onDismiss()
        }
    }
    fun change(before: JsonArray, after: JsonArray, saved: ScriptEditor.Draft? = null, undo: Boolean = false) {
        if (saved != null && editor.saving[saved.key] == saved.operation) return
        val operation = saved?.operation ?: Uuid.random()
        if (saved != null) editor.saving[saved.key] = operation
        editor.run(origin) {
            try {
                editor.queue.withLock {
                    source.edit(store, characters, operation, scriptFingerprint(after)) { latest ->
                        try {
                            checkNotNull(mergeScriptEdit(before, after, latest)).jsonArray
                        } catch (e: IllegalStateException) {
                            error(conflict)
                        }
                    }
                    editor.version++
                    if (undo) editor.undo.remove(origin) else editor.undo[origin] = after to before
                    if (saved != null && editor.drafts[saved.key] == saved) {
                        editor.drafts.remove(saved.key)
                        if (editor.editing == saved.key) editor.editing = null
                    }
                }
            } finally {
                if (saved != null) editor.saving.remove(saved.key)
            }
        }
    }
    fun toggle(targets: List<ScriptItem>, enabled: Boolean) {
        val next = targets.fold(scripts) { tree, item -> tree.changeScript(item, "enabled", JsonPrimitive(enabled)) }
        change(scripts, next)
    }
    fun select(item: ScriptItem) {
        val current = editor.selected
        editor.selected = if (item.identity in current) current - item.identity else current + item.identity
    }
    fun importDirectory(destination: ScriptSource, documents: List<ScriptEditor.Document>) {
        editor.run(destination.name) {
            val failed = mutableListOf<ScriptEditor.Document>()
            val additions = mutableListOf<Pair<List<ImportedFolder>, JsonArray>>()
            withContext(Dispatchers.IO) {
                val pending = ArrayDeque(documents)
                val visited = mutableSetOf<String>()
                while (pending.isNotEmpty()) {
                    val document = pending.removeFirst()
                    val node = document.node
                    try {
                        if (node.isDirectory) {
                            if (!visited.add(node.stableId)) continue
                            val path = document.path + ImportedFolder(Uuid.random(), document.name)
                            node.listChildren().forEach { pending.addLast(ScriptEditor.Document(it, path)) }
                        } else {
                            val content = node.openInputStream()?.bufferedReader()?.use { it.readText() } ?: error(document.name)
                            additions.add(document.path to readScriptFile(content, document.name))
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        failed.add(document)
                    }
                }
            }
            editor.failed[destination.name] = failed
            if (additions.isNotEmpty()) editor.queue.withLock {
                var undo: Pair<JsonArray, JsonArray>? = null
                destination.edit(store, characters) { previous ->
                    additions.fold(previous) { tree, (path, children) ->
                        tree.inScriptFolder(path) { JsonArray(it + children) }
                    }.also { undo = it to previous }
                }
                undo?.let { editor.undo[destination.name] = it }
                editor.version++
            }
            editor.status[destination.name] = (listOf(context.getString(R.string.tavern_script_received, additions.sumOf { it.second.size })) +
                failed.map { context.getString(R.string.assistant_importer_import_failed) + " · " + it.label }).joinToString("\n")
        }
    }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val destination = editor.pickingFrom ?: return@rememberLauncherForActivityResult
        editor.pickingFrom = null
        if (uri != null) editor.run(destination.name) {
            val root = withContext(Dispatchers.IO) { WorkspaceFolderImporter(context.contentResolver).openTree(uri) }
            importDirectory(destination, listOf(ScriptEditor.Document(root, emptyList())))
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val destination = editor.pickingFrom ?: return@rememberLauncherForActivityResult
        editor.pickingFrom = null
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        editor.run(destination.name) {
            val failures = mutableListOf<String>()
            val imported = withContext(Dispatchers.IO) {
                buildList {
                    for (uri in uris) {
                        var file = uri.lastPathSegment ?: "script.json"
                        try {
                            file = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                                if (it.moveToFirst()) it.getString(0) else null
                            } ?: file
                            val content = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                                ?: error(file)
                            addAll(readScriptFile(content, file))
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            failures.add(file)
                        }
                    }
                }
            }
            if (imported.isNotEmpty()) editor.queue.withLock {
                var undo: Pair<JsonArray, JsonArray>? = null
                destination.edit(store, characters) { latest ->
                    JsonArray(latest + imported).also { undo = it to latest }
                }
                undo?.let { editor.undo[destination.name] = it }
                editor.version++
            }
            editor.status[destination.name] = (listOf(context.getString(R.string.tavern_script_received, imported.size)) +
                failures.map { context.getString(R.string.assistant_importer_import_failed) + " · " + it }).joinToString("\n")
        }
    }
    val writer = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val selection = editor.export
        if (uri != null && selection != null) editor.run(origin) {
            val reduced = withContext(Dispatchers.IO) {
                val shared = PresetPorting.forSharing(selection)
                checkNotNull(context.contentResolver.openOutputStream(uri)).buffered().use {
                    shared.writeTavernJson(it)
                }
                shared !== selection
            }
            if (reduced) editor.status[origin] = context.getString(R.string.tavern_shared_without_connection)
            editor.export = null
        }
    }
    ModalBottomSheet(
        onDismissRequest = ::leave,
        sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
        sheetGesturesEnabled = false,
        dragHandle = null,
    ) {
        Column(Modifier.fillMaxWidth().fillMaxHeight().imePadding().padding(horizontal = 12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(if (owner == null) R.string.tavern_global_scripts else R.string.tavern_scripts), style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f))
                if (draft != null) TextButton(enabled = editor.saving[draft.key] != draft.operation, onClick = {
                    val item = draft.item
                    val before = draft.before
                    val next = if (item == null) {
                        val name = context.getString(R.string.tavern_scripts)
                        val entry = readScriptFile(draft.text, "$name.js").single().jsonObject
                        JsonArray(before + JsonObject(entry + ("id" to JsonPrimitive(draft.operation.toString()))))
                    } else {
                        val edited = before.changeScript(item, "content", JsonPrimitive(draft.text))
                        if (!repairing) edited else edited.changeScript(item, "type", JsonPrimitive("script"))
                            .changeScript(item, "enabled", JsonPrimitive(false))
                    }
                    change(before, next, draft)
                }) { Text(stringResource(if (repairing) R.string.tavern_script_repair else R.string.assistant_page_save)) }
                TextButton(onClick = ::leave) {
                    Text(stringResource(if (editor.selecting) R.string.tavern_script_exit_selection else R.string.back))
                }
            }
            if (conversationId != null && owner != null && !editor.selecting && draft == null) {
                var hidden by key(owner.id) { rememberSharedPreferenceBoolean("tavern-collapse:${owner.id}") }
                if (hidden) TextButton(onClick = { hidden = false; onDismiss() }) {
                    Text(stringResource(R.string.tavern_restore_buttons))
                }
                activePage?.let { active ->
                    val token by active.followups.collectAsStateWithLifecycle()
                    token?.let { key ->
                        TextButton(onClick = { active.preventFollowups(key) }) { Text(stringResource(R.string.tavern_no_followups)) }
                    }
                }
            }
            editor.status[origin]?.let { message ->
                SelectionContainer {
                    Text(message, modifier = Modifier.heightIn(max = 110.dp).verticalScroll(rememberScrollState()),
                        style = MaterialTheme.typography.bodySmall)
                }
                val failures = editor.failed[origin].orEmpty()
                if (failures.isNotEmpty()) TextButton(onClick = { importDirectory(source, failures) }) {
                    Text(stringResource(R.string.chat_page_voice_retry))
                }
            }
            if (draft != null) {
                SelectionContainer {
                    Text(draft.item?.name?.ifBlank { stringResource(R.string.regex_script_unnamed) }
                        ?: stringResource(R.string.tavern_script_paste))
                }
                OutlinedTextField(value = draft.text, onValueChange = {
                    editor.drafts[draft.key] = draft.copy(text = it, operation = Uuid.random())
                }, modifier = Modifier.fillMaxWidth().heightIn(min = 112.dp, max = 380.dp))
                return@Column
            }
            if (!editor.selecting) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                if (owner != null) Box {
                    TextButton(onClick = { chooseSource = true }) {
                        Text(sources[origin] ?: stringResource(R.string.tavern_script_source), maxLines = 1,
                            overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 170.dp))
                    }
                    DropdownMenu(expanded = chooseSource, onDismissRequest = { chooseSource = false }) {
                        for ((key, label) in sources) DropdownMenuItem(text = { Text(label) }, onClick = {
                            chooseSource = false
                            if (origin != key) {
                                editor.source = key
                                editor.selected = emptySet()
                                editor.selecting = false
                                editor.selectedOnly = false
                            }
                        })
                    }
                }
                TextButton(enabled = rows != null, onClick = {
                    editor.pickingFrom = source
                    picker.launch(arrayOf("*/*"))
                }) { Text(stringResource(R.string.prompt_tpl_import_confirm)) }
                TextButton(enabled = rows != null, onClick = {
                    editor.pickingFrom = source
                    folderPicker.launch(null)
                }) { Text(stringResource(R.string.tavern_script_directory)) }
                TextButton(enabled = rows != null, onClick = { open(null) }) { Text(stringResource(R.string.tavern_script_paste)) }
            }
            if (!editor.selecting && origin != "global") Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(if (origin == "preset") R.string.tavern_script_enable else R.string.assistant_page_enabled))
                    Text(stringResource(R.string.tavern_script_description), style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = if (origin == "preset") checkNotNull(owner).tavernScriptsEnabled else origin in live.tavern.scriptSources,
                    onCheckedChange = { value -> editor.run(origin) { source.setEnabled(store, value) } })
            }
            val filtered = items.filter { it.name.contains(editor.query, true) && (!editor.onlyEnabled || it.enabled) }
            val targets = items.filter { it.identity in editor.selected }
            val visible = if (editor.selectedOnly) targets else filtered
            if (editor.selecting) {
                val hidden = targets.size - filtered.count { it.identity in editor.selected }
                Text(
                    stringResource(R.string.tavern_script_selection, sources[origin].orEmpty(), targets.size, hidden),
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                    TextButton(enabled = editor.selectedOnly || targets.isNotEmpty(), onClick = { editor.selectedOnly = !editor.selectedOnly }) {
                        Text(stringResource(if (editor.selectedOnly) R.string.tavern_script_back_results else R.string.tavern_script_show_selected))
                    }
                    TextButton(enabled = !editor.selectedOnly && filtered.isNotEmpty(), onClick = {
                        editor.selected = editor.selected + filtered.map { it.identity }
                    }) { Text(stringResource(R.string.tavern_script_select_visible, filtered.size)) }
                    TextButton(enabled = targets.isNotEmpty(), onClick = { editor.selected = emptySet(); editor.selectedOnly = false }) {
                        Text(stringResource(R.string.tavern_script_clear_selection))
                    }
                }
            }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                if (!editor.selecting) TextButton(onClick = { editor.selecting = true }) {
                    Text(stringResource(R.string.workspace_device_files_select))
                }
                TextButton(onClick = { editor.onlyEnabled = !editor.onlyEnabled; editor.selectedOnly = false }) {
                    Text((if (editor.onlyEnabled) "✓ " else "") + stringResource(R.string.tavern_script_only_enabled))
                }
                if (editor.selecting) {
                    val roots = targets.filter { row ->
                        targets.none { it.folder && row.path.size > it.path.size && row.path.take(it.path.size) == it.path }
                    }
                    TextButton(enabled = roots.isNotEmpty(), onClick = { toggle(roots, true) }) { Text(stringResource(R.string.assistant_page_enabled)) }
                    TextButton(enabled = roots.isNotEmpty(), onClick = { toggle(roots, false) }) { Text(stringResource(R.string.tavern_script_disable)) }
                    TextButton(enabled = targets.isNotEmpty(), onClick = {
                        val chosen = editor.selected
                        editor.run(origin) {
                            val before = source.read(store.settingsFlow.value, characters)
                            change(before, before.duplicateScripts(chosen))
                        }
                    }) { Text(stringResource(R.string.assistant_page_clone)) }
                }
                TextButton(enabled = rows != null && (!editor.selecting || targets.isNotEmpty()), onClick = {
                    val chosen = editor.selected.takeIf { editor.selecting }
                    editor.run(origin) {
                        val latest = source.read(store.settingsFlow.value, characters)
                        editor.export = if (chosen != null) latest.selectedScripts(chosen) else latest
                        writer.launch("scripts.json")
                    }
                }) { Text(stringResource(R.string.export_title)) }
                editor.undo[origin]?.let { (before, after) ->
                    TextButton(onClick = { change(before, after, undo = true) }) { Text(stringResource(R.string.qubagu_mark_undo)) }
                }
            }
            if (items.isNotEmpty()) OutlinedTextField(value = editor.query, onValueChange = {
                editor.query = it
                editor.selectedOnly = false
            },
                singleLine = true, placeholder = { Text(stringResource(R.string.setting_page_built_in_tools_search)) },
                modifier = Modifier.fillMaxWidth())
            LazyColumn(modifier = Modifier.fillMaxWidth().weight(1f, fill = false)) {
                items(visible, key = { it.identity }) { item ->
                    val known = item.folder || item.raw["type"] == JsonPrimitive("script")
                    Row(Modifier.fillMaxWidth().padding(start = (item.path.lastIndex * 10).dp)
                        .combinedClickable(onClick = {
                            if (editor.selecting) select(item) else if (!item.folder) open(item)
                        }, onLongClick = {
                            if (!editor.selecting) editor.selecting = true
                            editor.selected = editor.selected + item.identity
                        }).heightIn(min = 46.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (editor.selecting) Checkbox(checked = item.identity in editor.selected, onCheckedChange = { select(item) })
                        Column(Modifier.weight(1f)) {
                            Text(item.name.ifBlank {
                                stringResource(when {
                                    item.folder -> R.string.tavern_script_unnamed_folder
                                    known -> R.string.regex_script_unnamed
                                    else -> R.string.tavern_script_file
                                })
                            },
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (!known) Text(stringResource(R.string.tavern_script_unavailable), style = MaterialTheme.typography.bodySmall)
                            else if (!item.folder && !editor.selecting) {
                                val status = buttonStatus?.get("$origin/${item.identity}")?.jsonObject
                                val names = status?.get("names")?.jsonArray?.map { it.jsonPrimitive.content } ?: item.visibleButtons
                                val hidden = status?.get("hidden")?.jsonPrimitive?.boolean ?: !item.definedButtons.isNullOrEmpty()
                                val label = when {
                                    names.isNotEmpty() -> stringResource(R.string.tavern_buttons_visible, names.joinToString(" · "))
                                    status?.get("error") != null -> null
                                    hidden -> stringResource(R.string.tavern_buttons_hidden)
                                    status != null -> stringResource(R.string.tavern_buttons_empty)
                                    else -> stringResource(R.string.tavern_buttons_none)
                                }
                                if (label != null) Text(label, style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                status?.get("error")?.let {
                                    Text(when {
                                        status["pending"] == JsonPrimitive(true) -> stringResource(R.string.tavern_pending_startup)
                                        status["uncertain"] == JsonPrimitive(true) -> stringResource(R.string.tavern_uncertain_startup)
                                        else -> stringResource(R.string.tavern_script_load_error) + " · " + it.jsonPrimitive.content
                                    },
                                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                        if (known && !editor.selecting) Switch(checked = item.raw["enabled"] == JsonPrimitive(true),
                            onCheckedChange = { toggle(listOf(item), it) })
                    }
                }
            }
        }
    }
}

@Composable
private fun HeldScriptEdits(edits: TavernScriptEdits) {
    val heldEdits by edits.heldEdits.collectAsStateWithLifecycle()
    val problem by edits.problem.collectAsStateWithLifecycle()
    problem?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    if (heldEdits.isNotEmpty()) {
        var expanded by remember(edits) { mutableStateOf(false) }
        TextButton(onClick = { expanded = !expanded }) {
            Text(stringResource(R.string.tavern_script_held) + " · " + heldEdits.size)
        }
        if (expanded) {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 160.dp).padding(horizontal = 12.dp)) {
                items(heldEdits.entries.toList(), key = { it.key }) { (id, value) ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        SelectionContainer(Modifier.weight(1f)) { Text(value, Modifier.padding(vertical = 6.dp)) }
                        TextButton(onClick = { edits.removeEdit(id) }) { Text(stringResource(R.string.assistant_page_remove)) }
                    }
                }
            }
        }
    }
}
