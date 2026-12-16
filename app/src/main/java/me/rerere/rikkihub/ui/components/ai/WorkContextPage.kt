package me.rerere.rikkihub.ui.components.ai

import android.content.Context
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.ai.tools.GENERIC_EXPERT_ID
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.service.*
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.MatchedText
import me.rerere.rikkihub.ui.components.ui.textSearchField
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.utils.generateUnifiedDiff
import me.rerere.rikkihub.utils.writeClipboardText
import org.koin.compose.koinInject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.uuid.Uuid

private val requestTime = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())
private data class RequestRef(val id: Uuid, val run: String, val sequence: Long? = null)

@Composable
internal fun WorkContextPage(
    modifier: Modifier = Modifier,
    conversationId: Uuid? = null,
    anchor: String? = null,
    runId: String? = null,
    query: String = "",
    open: ((Screen.Work) -> Unit)? = null,
    back: (() -> Unit)? = null,
    focused: Boolean = true,
    onOpenChat: (Uuid, Uuid?) -> Unit,
) {
    val conversationRepo = koinInject<ConversationRepository>()
    val chat = koinInject<ChatService>()
    val context = LocalContext.current
    val nav = LocalNavController.current
    val scope = rememberCoroutineScope()
    val changes by ContextJournal.changes.collectAsState()
    val count by ContextJournal.overrideCount.collectAsState()
    var current by remember(conversationId, runId) {
        mutableStateOf(if (runId != null && conversationId != null) RequestRef(conversationId, runId) else null)
    }
    var baseline by remember { mutableStateOf<RequestRef?>(null) }
    var managing by remember { mutableStateOf(false) }
    var settings by remember { mutableStateOf(false) }
    var clearRecords by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<TemporarySelection?>(null) }
    var requestQuery by remember(query) { mutableStateOf(query) }
    var limit by remember(requestQuery) { mutableIntStateOf(30) }
    var problem by remember { mutableStateOf(false) }
    var hits by remember { mutableStateOf<List<ContextRequestHit>?>(null) }
    var titles by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var record by remember(current) { mutableStateOf<RecordedRequest?>(null) }

    fun perform(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        problem = false
        scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { problem = true }
            finally { busy = false }
        }
    }

    fun locate(id: Uuid, origin: String) {
        val key = origin.substringAfter('/')
        val target = when (origin.substringBefore('/')) {
            "assistant" -> Screen.AssistantPrompt(key)
            "character" -> Screen.CharacterDetail(key)
            "book" -> Screen.Lorebook(key)
            "library" -> Screen.Prompts(0)
            "memory" -> Screen.AssistantMemory(key)
            "board" -> Screen.Work("projects", target = "post", id = origin.substringAfterLast('/'))
            "vault" -> {
                val path = key.split('/')
                val offset = path.getOrNull(2)?.toLongOrNull()
                Screen.Work("vault", target = "entry", id = path.first(), extra = path.getOrNull(1),
                    query = offset?.let { "@byte:$it" }.orEmpty())
            }
            else -> null
        }
        if (target != null) nav.navigate(target)
        else perform {
            val message = Uuid.parseOrNull(key)
            val node = message?.let { conversationRepo.getConversationById(id, seedBaseline = false)?.getMessageNodeByMessageId(it)?.id }
            onOpenChat(id, node)
        }
    }

    fun close() {
        when {
            editing != null -> editing = null
            settings -> settings = false
            managing -> managing = false
            baseline != null -> {
                current = baseline
                baseline = null
            }
            current != null && runId != null && back != null -> back()
            current != null -> current = null
        }
    }
    BackHandler(focused && (managing || settings || current != null || baseline != null), ::close)
    LaunchedEffect(conversationId, anchor, runId) {
        if (conversationId != null && !anchor.isNullOrBlank() && runId == null) {
            ContextJournal.page(conversationId, anchor = anchor).records.firstOrNull()?.let { current = RequestRef(conversationId, it.id) }
        }
    }
    LaunchedEffect(requestQuery, conversationId, limit, changes, current, managing, baseline) {
        if (current != null && !managing) return@LaunchedEffect
        try {
            if (requestQuery.isNotBlank()) delay(180)
            val result = ContextJournal.searchRequests(requestQuery, limit + 1, if (baseline == null) conversationId else null)
            val ids = result.map { it.conversationId } + ContextJournal.overrides().map { it.conversationId }
            titles = conversationRepo.getActiveConversationSummaries(ids.map(Uuid::toString)).mapValues { it.value.title }
            hits = result.filter { it.conversationId.toString() in titles }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { problem = true }
    }
    LaunchedEffect(current, changes) {
        val ref = current ?: return@LaunchedEffect
        try {
            record = readRecordedRequest(ref.id, ref.run, ref.sequence, query)
            problem = record == null
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { problem = true }
    }
    Column(modifier.padding(horizontal = 12.dp).testTag("context_requests")) {
        if (problem) Text(stringResource(R.string.journal_storage_error), color = MaterialTheme.colorScheme.error)
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        val ref = current
        val data = record
        val edit = editing
        when {
            edit != null -> key(edit) {
                TemporaryEditor(edit, chat, conversationRepo, busy, ::close) { rule, roles ->
                    perform {
                        val previous = ContextJournal.policy(edit.conversationId, edit.role)
                        val updated = previous.copy(temporary = previous.temporary + (edit.key to rule))
                        chat.editContext(edit.conversationId, ContextEdit(edit.role, updated, previous, roles, edit.key))
                        editing = null
                    }
                }
            }
            settings -> {
                val prefs = remember(changes, conversationId) { ContextJournal.preferences(conversationId) }
                if (clearRecords && conversationId != null) AlertDialog(
                    onDismissRequest = { clearRecords = false },
                    title = { Text(stringResource(R.string.journal_clean)) },
                    text = { Text(stringResource(R.string.journal_confirm_clean)) },
                    dismissButton = { TextButton({ clearRecords = false }) { Text(stringResource(R.string.cancel)) } },
                    confirmButton = { TextButton({
                        clearRecords = false
                        perform { ContextJournal.clearUnlocked(conversationId) }
                    }) { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) } },
                )
                JournalSettings(prefs, busy, onBack = ::close, onClean = { clearRecords = true }, global = conversationId == null,
                    onSave = { enabled, optedOut, capacity, archive ->
                        perform {
                            ContextJournal.configure(conversationId, enabled, optedOut, capacity, prefs, archive)
                            settings = false
                        }
                    })
            }
            managing -> TemporaryList(titles, changes, ::close, { editing = it }) { rows ->
                perform {
                    for ((owner, list) in rows.groupBy { it.conversationId to it.role }) {
                        val before = ContextJournal.policy(owner.first, owner.second)
                        val keys = list.filter { it.rule == before.temporary[it.key] }.map { it.key }
                        val after = before.copy(temporary = before.temporary - keys.toSet())
                        chat.editContext(owner.first, ContextEdit(owner.second, after, before))
                    }
                }
            }
            ref != null && data != null -> key(ref) {
                RecordedRequestView(data, baseline, query,
                    onRecords = if (runId == null || back == null) ::close else null,
                    onSelect = { current = ref.copy(sequence = it) },
                    onCompare = {
                        if (baseline == null) {
                            baseline = ref.copy(sequence = data.entry?.sequence)
                            requestQuery = ""
                            current = null
                        } else close()
                    },
                    onSource = ::locate,
                    onEdit = { source ->
                        val role = data.record.role
                        val existing = ContextJournal.policy(ref.id, role).temporary[source.link.key]
                        editing = TemporarySelection(ref.id, role, source.link.key,
                            existing ?: TemporaryContext(source.title, source.link.origin, source.text, source.text))
                    },
                    onOpenChat = { locate(ref.id, "message/${data.record.anchor}") })
            }
            ref != null -> if (!problem) LinearProgressIndicator(Modifier.fillMaxWidth())
                else if (baseline != null || runId == null || back == null) TextButton(onClick = ::close) {
                    Text(stringResource(if (baseline == null) R.string.chat_page_context_records else R.string.cancel))
                }
            else -> {
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    TextButton({ settings = true }, Modifier.testTag("context_settings")) { Text(stringResource(R.string.wc_settings)) }
                    TextButton({ managing = true }) { Text(stringResource(R.string.wc_active) + if (count > 0) " · $count" else "") }
                    TextButton({
                        perform {
                            val n = ContextMaintenance.refresh()
                            val notice = if (n < 0) context.getString(R.string.work_error) else context.getString(R.string.wc_rebuilt, n)
                            Toast.makeText(context, notice, Toast.LENGTH_LONG).show()
                        }
                    }) { Text(stringResource(R.string.wc_calibrate)) }
                }
                if (baseline != null) TextButton(::close) { Text(stringResource(R.string.wc_base) + " ×") }
                OutlinedTextField(requestQuery, { requestQuery = it }, Modifier.fillMaxWidth(), singleLine = true,
                    placeholder = { Text(stringResource(R.string.journal_search)) })
                val prefs = remember(changes, conversationId) { ContextJournal.preferences(conversationId) }
                if (!prefs.enabled || prefs.optedOut) TextButton({ settings = true }) {
                    Text(stringResource(if (prefs.optedOut) R.string.journal_excluded else R.string.journal_disabled))
                }
                val results = hits
                if (results == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                else LazyColumn(Modifier.fillMaxSize()) {
                    if (results.isEmpty()) item {
                        Text(stringResource(R.string.wc_empty), modifier = Modifier.padding(vertical = 18.dp))
                    }
                    items(results.take(limit), key = { it.runId }) { hit ->
                        Column(Modifier.fillMaxWidth().clickable {
                            if (baseline == null && open != null) {
                                open(Screen.Work("context", hit.conversationId.toString(), "request", hit.anchor, hit.runId, requestQuery))
                            } else current = RequestRef(hit.conversationId, hit.runId)
                        }.padding(vertical = 10.dp)) {
                            Text(hit.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                            val owner = titles[hit.conversationId.toString()].orEmpty()
                            Text("$owner · ${context.roleLabel(hit.role)} · ${hit.source.uppercase()} · ${requestTime.format(Instant.ofEpochMilli(hit.createdAt))}",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    if (results.size > limit) item {
                        TextButton({ limit += 30 }) { Text(stringResource(R.string.wc_more)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReadingSource.label(): String {
    val category = stringResource(when (link.kind) {
        "template", "prompt" -> R.string.assistant_page_system_prompt
        "world_info" -> R.string.regex_script_placement_world_info
        "memory" -> R.string.assistant_page_memory
        "tool_result" -> R.string.ctx_result
        "board" -> R.string.hub_messages
        "vault" -> R.string.work_documents
        "history" -> R.string.ctx_history
        else -> R.string.ctx_sources
    })
    return "$category · $title"
}

@Composable
private fun RecordedRequestView(
    request: RecordedRequest,
    baseline: RequestRef?,
    query: String,
    onRecords: (() -> Unit)?,
    onSelect: (Long) -> Unit,
    onCompare: () -> Unit,
    onSource: (Uuid, String) -> Unit,
    onEdit: (ReadingSource) -> Unit,
    onOpenChat: () -> Unit,
) {
    val context = LocalContext.current
    val record = request.record
    val ownerId = request.conversationId
    var mode by remember { mutableIntStateOf(0) }
    var search by remember { mutableStateOf(query) }
    var comparison by remember { mutableStateOf<String?>(null) }
    var changed by remember { mutableStateOf<List<ChangedSource>>(emptyList()) }
    var computing by remember { mutableStateOf(baseline != null) }
    val scope = rememberCoroutineScope()
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).bufferedWriter().use {
                        it.write(request.redactedExport())
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { Toast.makeText(context, R.string.journal_storage_error, Toast.LENGTH_SHORT).show() }
        }
    }
    LaunchedEffect(request, baseline) {
        if (baseline != null) {
            computing = true
            try {
                val before = readRecordedRequest(baseline.id, baseline.run, baseline.sequence)
                comparison = before?.let { compareRequests(it, request) }
                changed = if (before == null) emptyList() else changedSources(before, request)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { comparison = null }
            finally { computing = false }
        }
    }
    request.cliVersion?.let { AgyFirstNotice(it) }
    Row(Modifier.horizontalScroll(rememberScrollState())) {
        if (onRecords != null && baseline == null) TextButton(onRecords) { Text(stringResource(R.string.chat_page_context_records)) }
        TextButton(onOpenChat) { Text(stringResource(R.string.hub_chats)) }
        TextButton(onCompare) { Text(stringResource(if (baseline == null) R.string.wc_compare else R.string.cancel)) }
        if (mode == 1 && request.raw.length <= 200_000) TextButton({ context.writeClipboardText(request.raw) }) {
            Text(stringResource(R.string.copy))
        }
        TextButton({ exporter.launch("request-${record.createdAt}.json") }) { Text(stringResource(R.string.wc_export)) }
    }
    Text("${context.roleLabel(record.role)} · ${record.source.uppercase()} · ${requestTime.format(Instant.ofEpochMilli(record.createdAt))}",
        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (request.available.size > 1) Row(Modifier.horizontalScroll(rememberScrollState())) {
        request.available.forEachIndexed { i, item ->
            TextButton({ onSelect(item.sequence) }, enabled = item != request.entry) { Text("#${i + 1}  ${item.title}") }
        }
    }
    Row(Modifier.horizontalScroll(rememberScrollState())) {
        val labels = buildList {
            add(0 to R.string.wc_read)
            if (request.raw.isNotBlank()) add(1 to R.string.wc_raw)
            if (request.omitted.isNotEmpty()) add(2 to R.string.wc_unused)
            if (baseline != null) add(3 to R.string.wc_compare)
        }
        labels.forEach { (i, name) ->
            TextButton(onClick = { mode = i }) {
                Text(stringResource(name), color = if (i == mode) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = if (i == mode) FontWeight.Bold else FontWeight.Normal)
            }
        }
    }
    LaunchedEffect(baseline) {
        if (baseline != null) mode = 3 else if (mode == 3) mode = 0
    }
    if (mode == 0 || mode == 1) {
        RequestBody(request, mode == 1, search, { search = it }, onSource, onEdit)
        return
    }
    OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth(), singleLine = true,
        placeholder = { Text(stringResource(R.string.journal_search)) })
    fun matches(value: String) = search.isBlank() || value.contains(search, ignoreCase = true)
    key(mode, search) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when (mode) {
                2 -> items(request.omitted.filter { matches(it.title) || matches(it.source) }) { item ->
                    val fields = item.title.split(" · ", limit = 3)
                    val reason = ContextSection(item.kind, item.title, "", omitted = fields.getOrNull(1)).omissionLabel()
                    Text(fields.last(), style = MaterialTheme.typography.titleSmall)
                    Text(reason.orEmpty(), style = MaterialTheme.typography.bodySmall)
                    if ('/' in item.source || item.source == "library") TextButton({ onSource(ownerId, item.source) }) {
                        Text(stringResource(R.string.wc_open))
                    }
                }
                else -> {
                    if (computing) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    else {
                        val body = comparison
                        items(changed) { change ->
                            TextButton({ onSource(change.id, change.source.link.origin) }) {
                                Text(change.delta + "  " + change.source.label(), maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        when {
                            body == null -> item { Text(stringResource(R.string.wc_unknown)) }
                            body.isEmpty() -> item { Text(stringResource(R.string.wc_identical)) }
                            else -> {
                                if (body.length <= 200_000) item { TextButton({ context.writeClipboardText(body) }) { Text(stringResource(R.string.copy)) } }
                                val blocks = body.chunked(4096).filter { matches(it) }
                                if (blocks.isEmpty()) item { Text(stringResource(R.string.wc_empty)) }
                                items(blocks) { text ->
                                    if (body.length > 200_000) TextButton({ context.writeClipboardText(text) }) {
                                        Text(stringResource(R.string.copy))
                                    }
                                    SelectionContainer { Text(text, style = MaterialTheme.typography.bodySmall) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RequestBody(
    request: RecordedRequest,
    raw: Boolean,
    query: String,
    onQuery: (String) -> Unit,
    onSource: (Uuid, String) -> Unit,
    onEdit: (ReadingSource) -> Unit,
) {
    val context = LocalContext.current
    val document = remember(request, raw) { RequestText(request, raw) }
    val tag = if (raw) "context_raw" else "context_read"
    val hit = textSearchField(document.text, query, onQuery, tag)
    val sourceActions: @Composable (ReadingSource) -> Unit = { source ->
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(source.label(), Modifier.weight(1f), style = MaterialTheme.typography.labelMedium,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            TextButton({ onSource(request.conversationId, source.link.origin) }) { Text(stringResource(R.string.wc_open)) }
            if (request.record.role != "compression") TextButton({ onEdit(source) }) { Text(stringResource(R.string.wc_active)) }
        }
    }
    if (raw || query.isNotBlank()) {
        val related = remember(document, hit) { if (hit == null) emptyList() else document.sourcesAt(hit) }
        if (related.isNotEmpty()) Column(Modifier.heightIn(max = 100.dp).verticalScroll(rememberScrollState())) {
            for (source in related) sourceActions(source)
        }
        if (hit != null || query.isBlank()) MatchedText(document.text, query, hit, tag, contextLines = 1) { _, _, block ->
            if (document.text.length > 200_000) TextButton({ context.writeClipboardText(block) }) {
                Text(stringResource(R.string.copy))
            }
        }
        return
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 8.dp)) {
        if (request.parts.isEmpty()) item { Text(stringResource(R.string.wc_empty)) }
        request.parts.forEachIndexed { index, part ->
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val usage = part.tokens?.let { " · ≈ $it Token" }.orEmpty()
                    Text("${index + 1}  ${part.title}$usage", Modifier.weight(1f), color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.labelLarge)
                    if (part.body.length <= 200_000) TextButton({ context.writeClipboardText(part.body) }) {
                        Text(stringResource(R.string.copy))
                    }
                }
            }
            items(part.sources) { sourceActions(it) }
            val chunks = (part.body.length + 4095) / 4096
            items(chunks) { block ->
                fun boundary(page: Int): Int {
                    val offset = minOf(page * 4096, part.body.length)
                    return if (part.body.getOrNull(offset)?.isLowSurrogate() == true) offset - 1 else offset
                }
                val text = remember(part.body, block) { part.body.substring(boundary(block), boundary(block + 1)) }
                if (part.body.length > 200_000) TextButton({ context.writeClipboardText(text) }) {
                    Text(stringResource(R.string.copy))
                }
                SelectionContainer { Text(text, style = MaterialTheme.typography.bodyMedium) }
            }
        }
    }
}

@Composable
internal fun AgyFirstNotice(version: String) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("context_notice", Context.MODE_PRIVATE) }
    var shown by remember(version) { mutableStateOf(prefs.getBoolean("agy:$version", false)) }
    fun accept() {
        shown = true
        prefs.edit().putBoolean("agy:$version", true).apply()
    }
    if (!shown) AlertDialog(
        onDismissRequest = ::accept,
        title = { Text("Antigravity CLI") },
        text = {
            Text(if (me.rerere.rikkihub.data.cli.AgyPromptTemplate.supports(version)) stringResource(R.string.wc_agy, version)
                else version + " · " + stringResource(R.string.journal_reconstruction_gap_version))
        },
        confirmButton = { TextButton(onClick = ::accept) { Text(stringResource(R.string.confirm)) } },
    )
}

@Composable
private fun TemporaryEditor(
    selection: TemporarySelection,
    chat: ChatService,
    conversations: ConversationRepository,
    busy: Boolean,
    onBack: () -> Unit,
    onSave: (TemporaryContext, Set<String>) -> Unit,
) {
    val context = LocalContext.current
    val rule = selection.rule
    val changed by ContextJournal.changedSources.collectAsState()
    val latest = changed[selection]
    val diff by produceState<String?>(null, latest) {
        if (latest != null) value = withContext(Dispatchers.Default) { generateUnifiedDiff(rule.original, latest, rule.title) }
    }
    var text by remember { mutableStateOf(rule.replacement ?: rule.original) }
    var exclude by remember { mutableStateOf(rule.replacement == null) }
    var others by remember { mutableStateOf(emptySet<String>()) }
    val roles by produceState<Map<String, String>>(emptyMap(), selection) {
        val conversation = conversations.getConversationById(selection.conversationId, seedBaseline = false) ?: return@produceState
        val route = chat.boardSteward?.route(conversation)
        value = buildMap {
            put("main", context.roleLabel("main"))
            if (route != null) {
                if (route.mode != CollaborationMode.SOLO) put("companion", route.specialist?.name ?: context.roleLabel("companion"))
                put("expert:$GENERIC_EXPERT_ID", context.roleLabel("expert:$GENERIC_EXPERT_ID"))
                for (preset in route.presets) if (preset.enabled) put("expert:${preset.id}", preset.name)
            }
        } - selection.role
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("${context.roleLabel(selection.role)} · ${rule.title}", style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.wc_until), style = MaterialTheme.typography.bodySmall)
        Text(stringResource(R.string.wc_origin), style = MaterialTheme.typography.labelLarge)
        SelectionContainer { Text(rule.original, style = MaterialTheme.typography.bodyMedium) }
        if (latest != null) {
            Text(stringResource(R.string.wc_latest), color = MaterialTheme.colorScheme.primary)
            SelectionContainer { Text(diff ?: latest, style = MaterialTheme.typography.bodySmall) }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(exclude, onCheckedChange = { exclude = it })
            Text(stringResource(R.string.wc_exclude))
        }
        if (!exclude) OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth().heightIn(min = 112.dp, max = 320.dp))
        if (roles.isNotEmpty()) Text(stringResource(R.string.wc_selection), style = MaterialTheme.typography.labelLarge)
        for ((key, label) in roles) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(key in others, onCheckedChange = { others = if (it) others + key else others - key })
                Text(label)
            }
        }
        Row {
            TextButton(onBack) { Text(stringResource(R.string.cancel)) }
            TextButton({ onSave(rule.copy(replacement = if (exclude) null else text), others) },
                enabled = !busy && (exclude || text.isNotBlank()), modifier = Modifier.testTag("temporary_save")) {
                Text(stringResource(R.string.common_save))
            }
        }
    }
}

@Composable
private fun TemporaryList(
    titles: Map<String, String>,
    changes: Long,
    onBack: () -> Unit,
    onEdit: (TemporarySelection) -> Unit,
    onRemove: (List<TemporarySelection>) -> Unit,
) {
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf<List<TemporarySelection>?>(null) }
    val changed by ContextJournal.changedSources.collectAsState()
    val selections = remember(changes, query, titles) {
        ContextJournal.overrides().filter {
            if (it.conversationId.toString() !in titles) return@filter false
            query.isBlank() || listOf(titles[it.conversationId.toString()].orEmpty(), context.roleLabel(it.role),
                it.rule.title, it.rule.origin, it.key).any { text -> text.contains(query, true) }
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(onBack) { Text(stringResource(R.string.back)) }
        TextButton({ confirm = selections }, enabled = selections.isNotEmpty()) { Text(stringResource(R.string.wc_cancel_all)) }
    }
    OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
        placeholder = { Text(stringResource(R.string.wc_filter)) })
    LazyColumn(Modifier.fillMaxSize()) {
        if (selections.isEmpty()) item { Text(stringResource(R.string.wc_no_rules), Modifier.padding(vertical = 18.dp)) }
        items(selections) { item ->
            Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
                Text(titles[item.conversationId.toString()].orEmpty() + " · " + context.roleLabel(item.role),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                Text(item.rule.title, style = MaterialTheme.typography.titleSmall)
                if (item in changed) Text(stringResource(R.string.wc_latest), color = MaterialTheme.colorScheme.primary)
                Text(item.rule.replacement ?: stringResource(R.string.wc_exclude), maxLines = 4, overflow = TextOverflow.Ellipsis)
                Row {
                    TextButton({ onEdit(item) }) { Text(stringResource(R.string.edit)) }
                    TextButton({ onRemove(listOf(item)) }) { Text(stringResource(R.string.wc_undo)) }
                }
            }
        }
    }
    confirm?.let { selected ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(stringResource(R.string.wc_undo)) },
            text = { Text(stringResource(R.string.wc_cancel_all) + " · " + selected.size) },
            dismissButton = { TextButton({ confirm = null }) { Text(stringResource(R.string.cancel)) } },
            confirmButton = { TextButton({ confirm = null; onRemove(selected) }) { Text(stringResource(R.string.confirm)) } },
        )
    }
}
