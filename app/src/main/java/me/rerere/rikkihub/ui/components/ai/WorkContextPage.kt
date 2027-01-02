package me.rerere.rikkihub.ui.components.ai

import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.ai.tools.GENERIC_EXPERT_ID
import me.rerere.rikkihub.data.freehand.FreehandMemorySummary
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.service.*
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.Card
import me.rerere.rikkihub.ui.components.ui.Checkbox
import me.rerere.rikkihub.ui.components.ui.ConnectedChoiceButtons
import me.rerere.rikkihub.ui.components.ui.ConnectedChoiceLabel
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.components.ui.MatchedText
import me.rerere.rikkihub.ui.components.ui.textSearchField
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceMarkdownEditor
import me.rerere.rikkihub.ui.pages.work.HubRow
import me.rerere.rikkihub.ui.pages.work.LocalWorkLeaveGuard
import me.rerere.rikkihub.ui.pages.work.WorkHeading
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.ui.theme.TitleGlyph
import me.rerere.rikkihub.utils.generateUnifiedDiff
import me.rerere.rikkihub.utils.writeClipboardText
import org.koin.compose.koinInject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.uuid.Uuid

private val requestTime = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())
private data class RequestRef(val id: Uuid, val run: String, val sequence: Long? = null) {
    companion object {
        val saver = listSaver<RequestRef?, Any>(
            save = { ref -> if (ref == null) emptyList() else listOf(ref.id.toString(), ref.run, ref.sequence ?: -1L) },
            restore = { RequestRef(Uuid.parse(it[0] as String), it[1] as String, (it[2] as Long).takeIf { n -> n >= 0 }) },
        )
    }
}

@Composable
internal fun FreehandWorkingMemory(
    memory: FreehandMemorySummary,
    busy: Boolean,
    onUndo: () -> Unit,
    onRestore: () -> Unit,
    contextDisplayToggle: me.rerere.rikkihub.ui.components.message.tools.ContextDisplayToggle? = null,
) {
    if (!memory.active && !memory.pending && !memory.canUndo && !memory.retainedDisplay) return
    val colors = MaterialTheme.colorScheme
    val toaster = LocalToaster.current
    val busyReason = stringResource(R.string.freehand_context_busy)
    val noUndoReason = stringResource(R.string.freehand_memory_no_undo)
    val originalReason = stringResource(R.string.freehand_memory_original)
    val badgeText = when {
        memory.pending -> stringResource(R.string.freehand_memory_pending)
        memory.active -> stringResource(R.string.freehand_memory_active)
        memory.retainedDisplay -> stringResource(R.string.freehand_memory_retained)
        else -> originalReason
    }
    val badgeBg = when {
        memory.pending -> colors.tertiaryContainer
        memory.active -> colors.primaryContainer
        else -> colors.surfaceContainerHigh
    }
    val badgeFg = when {
        memory.pending -> colors.onTertiaryContainer
        memory.active -> colors.onPrimaryContainer
        else -> colors.onSurfaceVariant
    }
    val note = when {
        busy -> R.string.freehand_context_busy
        !memory.active && !memory.pending && memory.retainedDisplay -> R.string.freehand_memory_retained_scope
        contextDisplayToggle?.following == true -> R.string.freehand_memory_scope_following
        else -> R.string.freehand_memory_scope
    }
    val canUndoNow = !busy && memory.canUndo
    val canRestoreNow = !busy && (memory.active || memory.pending || memory.retainedDisplay)
    Card(
        modifier = Modifier.fillMaxWidth().testTag("freehand_memory"),
        colors = CardDefaults.cardColors(containerColor = colors.surfaceContainerLow),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.freehand_memory),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                val badgeShape = RoundedCornerShape(6.dp)
                Surface(
                    shape = badgeShape,
                    color = badgeBg,
                    modifier = if (badgeBg == colors.surfaceContainerHigh) Modifier.border(
                        width = 0.75.dp,
                        color = colors.outlineVariant,
                        shape = badgeShape,
                    ) else Modifier,
                ) {
                    Text(
                        badgeText,
                        style = MaterialTheme.typography.labelSmall,
                        color = badgeFg,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }
            if (memory.active || memory.pending) {
                Text(
                    stringResource(
                        R.string.freehand_memory_counts,
                        memory.omittedTurnCount,
                        memory.customBlockCount,
                        memory.attachedImageCount,
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                stringResource(note),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (contextDisplayToggle?.hasChanges == true) {
                        FreehandActionButton(
                            label = stringResource(
                                if (contextDisplayToggle.showingOriginal) R.string.chat_context_show_organized
                                else R.string.chat_context_show_original
                            ),
                            available = true,
                            onClick = contextDisplayToggle.onToggle,
                            onUnavailableClick = {},
                        )
                    }
                    FreehandActionButton(
                        label = stringResource(R.string.freehand_memory_undo),
                        available = canUndoNow,
                        onClick = onUndo,
                        onUnavailableClick = { toaster.show(if (busy) busyReason else noUndoReason) },
                    )
                    FreehandActionButton(
                        label = stringResource(R.string.freehand_memory_restore),
                        available = canRestoreNow,
                        onClick = onRestore,
                        onUnavailableClick = { toaster.show(if (busy) busyReason else originalReason) },
                    )
                }
            }
        }
    }
}

@Composable
private fun FreehandActionButton(
    label: String,
    available: Boolean,
    onClick: () -> Unit,
    onUnavailableClick: () -> Unit,
) {
    val shape = MaterialTheme.shapes.small
    Box(
        modifier = Modifier
            .heightIn(min = 30.dp)
            .clip(shape)
            .clickable(role = Role.Button) {
                if (available) onClick() else onUnavailableClick()
            }
            .then(if (!available) Modifier.semantics { disabled() }.alpha(0.38f) else Modifier)
            .padding(horizontal = 6.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1,
        )
    }
}

@Composable
internal fun FreehandAgyContext(
    busy: Boolean,
    onCompact: (() -> Unit)?,
    onSummary: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.freehand_agy_context), style = MaterialTheme.typography.titleSmall)
        SelectionContainer {
            Text(stringResource(R.string.freehand_agy_input), style = MaterialTheme.typography.bodySmall)
        }
        if (busy) Text(stringResource(R.string.freehand_context_busy), style = MaterialTheme.typography.bodySmall)
        if (onCompact == null) {
            Text(stringResource(R.string.freehand_no_compact), style = MaterialTheme.typography.bodySmall)
        } else {
            TextButton(onClick = onCompact, enabled = !busy) { Text(stringResource(R.string.freehand_compact)) }
        }
        Text(stringResource(R.string.freehand_summary_hint), style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = onSummary, enabled = !busy) { Text(stringResource(R.string.freehand_summary)) }
    }
}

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
    var current by rememberSaveable(conversationId, runId, stateSaver = RequestRef.saver) {
        mutableStateOf(if (runId != null && conversationId != null) RequestRef(conversationId, runId) else null)
    }
    var baseline by rememberSaveable(stateSaver = RequestRef.saver) { mutableStateOf<RequestRef?>(null) }
    var managing by rememberSaveable { mutableStateOf(false) }
    var settings by rememberSaveable { mutableStateOf(false) }
    var clearRecords by remember { mutableStateOf(false) }
    var calibrate by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<TemporarySelection?>(null) }
    var modified by remember { mutableStateOf(false) }
    var discard by remember { mutableStateOf<(() -> Unit)?>(null) }
    val guard = LocalWorkLeaveGuard.current
    val pages = rememberSaveableStateHolder()
    var requestQuery by rememberSaveable(query) { mutableStateOf(query) }
    var compareQuery by rememberSaveable { mutableStateOf("") }
    val listQuery = if (baseline == null) requestQuery else compareQuery
    var limit by rememberSaveable(listQuery) { mutableIntStateOf(30) }
    var problem by remember { mutableIntStateOf(0) }
    var hits by remember(listQuery, baseline) { mutableStateOf<List<ContextRequestHit>?>(null) }
    var titles by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var record by remember(current) { mutableStateOf<RecordedRequest?>(null) }

    fun perform(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        problem = 0
        scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (_: IllegalArgumentException) { problem = R.string.settings_write_conflict }
            catch (_: Exception) { problem = R.string.journal_storage_error }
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
            "role" -> if (key.startsWith("expert:") && key != "expert:$GENERIC_EXPERT_ID") {
                Screen.SettingSubagentPresets(key.substringAfter(':'))
            } else null
            "board" -> Screen.Work("projects", target = "post", id = origin.substringAfterLast('/'))
            "vault" -> {
                val path = key.split('/')
                val offset = path.getOrNull(2)?.toLongOrNull()
                Screen.Work("vault", target = "entry", id = path.first(), extra = path.getOrNull(1),
                    query = offset?.let { "@byte:$it" }.orEmpty())
            }
            else -> null
        }
        if (target is Screen.Work && open != null) open(target)
        else if (target != null) nav.navigate(target)
        else perform {
            val message = Uuid.parseOrNull(key)
            val node = message?.let { conversationRepo.getConversationById(id, seedBaseline = false)?.getMessageNodeByMessageId(it)?.id }
            onOpenChat(id, node)
        }
    }

    fun close() {
        problem = 0
        when {
            editing != null -> editing = null
            settings -> settings = false
            managing -> managing = false
            baseline != null -> {
                current = baseline
                baseline = null
                compareQuery = ""
            }
            current != null && runId != null && back != null -> back()
            current != null -> current = null
        }
    }
    fun leave(action: () -> Unit) {
        if (busy) return
        if (modified) discard = action else action()
    }
    if (focused && (editing != null || settings)) {
        val check by rememberUpdatedState<(() -> Unit) -> Unit>(::leave)
        DisposableEffect(guard) {
            val action: (() -> Unit) -> Unit = { proceed -> check(proceed) }
            guard.beforeLeave = action
            onDispose { if (guard.beforeLeave === action) guard.beforeLeave = null }
        }
    }
    discard?.let { action ->
        AlertDialog(
            onDismissRequest = { discard = null },
            title = { Text(stringResource(R.string.work_unsaved)) },
            dismissButton = { TextButton({ discard = null }) { Text(stringResource(R.string.cancel)) } },
            confirmButton = {
                TextButton({
                    discard = null
                    modified = false
                    editing = null
                    settings = false
                    action()
                }) { Text(stringResource(R.string.workspace_editor_discard), color = MaterialTheme.colorScheme.error) }
            },
        )
    }
    var anchorOpened by rememberSaveable(conversationId, anchor) { mutableStateOf(false) }
    LaunchedEffect(conversationId, anchor, runId) {
        if (!anchorOpened && conversationId != null && !anchor.isNullOrBlank() && runId == null) {
            perform {
                ContextJournal.page(conversationId, anchor = anchor).records.firstOrNull()?.let { current = RequestRef(conversationId, it.id) }
            }
            anchorOpened = true
        }
    }
    LaunchedEffect(listQuery, conversationId, limit, changes, current, managing, baseline) {
        try {
            val ref = current
            val results = if (ref == null && !managing) {
                if (listQuery.isNotBlank()) delay(180)
                ContextJournal.searchRequests(listQuery, limit + 1, if (baseline == null) conversationId else null)
            } else emptyList()
            val ids = results.map { it.conversationId } + listOfNotNull(ref?.id, conversationId) +
                if (managing) ContextJournal.overrides().map { it.conversationId } else emptyList()
            titles = conversationRepo.getActiveConversationSummaries(ids.map(Uuid::toString)).mapValues { it.value.title }
            if (ref == null && !managing) hits = results.filter { it.conversationId.toString() in titles }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { problem = R.string.journal_storage_error }
    }
    LaunchedEffect(current, changes) {
        val ref = current ?: return@LaunchedEffect
        try {
            record = readRecordedRequest(ref.id, ref.run, ref.sequence, listQuery)
            if (record == null) problem = R.string.journal_missing
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { problem = R.string.journal_storage_error }
    }
    fun allRecords() {
        if (open != null) open(Screen.Work("context")) else close()
    }
    Column(modifier.padding(horizontal = 12.dp).testTag("context_requests")) {
        if (problem != 0) Text(stringResource(problem), color = MaterialTheme.colorScheme.error)
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        val ref = current
        val data = record
        val edit = editing
        val owner = titles[conversationId?.toString()].orEmpty()
        when {
            edit != null -> key(edit) {
                TemporaryEditor(edit, chat, conversationRepo, busy, titles[edit.conversationId.toString()].orEmpty(),
                    onBack = { leave { editing = null } }, onModified = { modified = it }) { rule, roles, previous ->
                    perform {
                        val updated = previous.copy(temporary = previous.temporary + (edit.key to rule))
                        chat.editContext(edit.conversationId, ContextEdit(edit.role, updated, previous, roles, edit.key))
                        modified = false
                        editing = null
                        Toast.makeText(context, if (rule.replacement == null) R.string.wc_excluded else R.string.wc_applied, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            settings -> {
                WorkHeading(stringResource(R.string.wc_settings), owner, onBack = { leave { settings = false } }, search = false)
                val savedPrefs = remember(conversationId) { ContextJournal.preferences(conversationId) }
                val prefs = remember(changes, savedPrefs) { savedPrefs.copy(usedBytes = ContextJournal.preferences(conversationId).usedBytes) }
                var status by remember { mutableStateOf(ContextMaintenance.lastCheck) }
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
                if (calibrate) AlertDialog(
                    onDismissRequest = { calibrate = false },
                    title = { Text(stringResource(R.string.wc_calibrate)) },
                    text = { Text(stringResource(R.string.hub_calibration_hint)) },
                    dismissButton = { TextButton({ calibrate = false }) { Text(stringResource(R.string.cancel)) } },
                    confirmButton = { TextButton({
                        calibrate = false
                        perform {
                            ContextMaintenance.refresh()
                            status = ContextMaintenance.lastCheck
                        }
                    }) { Text(stringResource(R.string.wc_calibrate)) } },
                )
                JournalSettings(prefs, busy, onBack = { leave { settings = false } }, onClean = { clearRecords = true }, global = conversationId == null,
                    onSave = { enabled, optedOut, capacity, archive ->
                        perform {
                            ContextJournal.configure(conversationId, enabled, optedOut, capacity, prefs, archive)
                            modified = false
                            settings = false
                        }
                    }, onModified = { modified = it }) {
                    TextButton({ calibrate = true }, enabled = !busy) { Text(stringResource(R.string.wc_calibrate)) }
                    status?.let { (stamp, n) ->
                        val result = if (n < 0) stringResource(R.string.work_error) else stringResource(R.string.wc_rebuilt, n)
                        Text(requestTime.format(Instant.ofEpochMilli(stamp)) + " · " + result, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            managing -> pages.SaveableStateProvider("manage") {
                TemporaryList(titles, changes, busy, ::close, { editing = it }) { rows ->
                    perform {
                        for ((ownerKey, list) in rows.groupBy { it.conversationId to it.role }) {
                            val before = ContextJournal.policy(ownerKey.first, ownerKey.second)
                            require(list.all { it.rule == before.temporary[it.key] })
                            val after = before.copy(temporary = before.temporary - list.map { it.key }.toSet())
                            chat.editContext(ownerKey.first, ContextEdit(ownerKey.second, after, before))
                        }
                        Toast.makeText(context, R.string.wc_removed, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            ref != null && data != null -> pages.SaveableStateProvider("${ref.run}/${data.entry?.sequence}/${baseline?.run}") {
                RecordedRequestView(data, baseline, listQuery, titles[ref.id.toString()].orEmpty(), count,
                    onBack = if (baseline != null || runId == null || back == null) ::close else null,
                    onRecords = ::allRecords,
                    onManage = { managing = true },
                    onSelect = { current = ref.copy(sequence = it) },
                    onCompare = {
                        baseline = ref.copy(sequence = data.entry?.sequence)
                        compareQuery = ""
                        current = null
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
            ref != null -> {
                WorkHeading(stringResource(R.string.hub_context), owner, onBack = ::close, search = false)
                if (problem == 0) LinearProgressIndicator(Modifier.fillMaxWidth())
                else TextButton(::allRecords) { Text(stringResource(R.string.wc_all_records)) }
            }
            else -> pages.SaveableStateProvider(if (baseline != null) "compare" else "records") {
                var searching by rememberSaveable { mutableStateOf(listQuery.isNotEmpty()) }
                val comparing = baseline != null
                fun filter(value: String) {
                    if (comparing) compareQuery = value else requestQuery = value
                }
                fun toggleSearch() {
                    searching = !searching
                    if (!searching) filter("")
                }
                val prefs = remember(changes, conversationId) { ContextJournal.preferences(conversationId) }
                WorkHeading(
                    if (comparing) stringResource(R.string.wc_base) else stringResource(R.string.hub_context),
                    subtitle = owner.takeUnless { comparing },
                    onBack = when {
                        searching -> ::toggleSearch
                        comparing -> ::close
                        else -> null
                    },
                    onSearch = ::toggleSearch,
                ) {
                    if (!comparing) ContextMenu(buildMap {
                        if (conversationId != null) put(R.string.wc_all_records, ::allRecords)
                        put(R.string.wc_settings) { settings = true }
                    })
                }
                if (searching) OutlinedTextField(listQuery, ::filter, Modifier.fillMaxWidth(), singleLine = true,
                    placeholder = { Text(stringResource(R.string.journal_search)) })
                if (!comparing && count > 0) HubRow(Glyphs.Options, stringResource(R.string.wc_active, count)) { managing = true }
                if (!comparing && (!prefs.enabled || prefs.optedOut)) TextButton({ settings = true }) {
                    Text(stringResource(if (prefs.optedOut) R.string.journal_excluded else R.string.journal_disabled))
                }
                val results = hits
                if (results == null && problem == 0) LinearProgressIndicator(Modifier.fillMaxWidth())
                else if (results != null) LazyColumn(Modifier.fillMaxSize()) {
                    if (results.isEmpty()) item {
                        Text(stringResource(R.string.wc_empty), modifier = Modifier.padding(vertical = 12.dp))
                        if (listQuery.isNotBlank() && open != null) TextButton({ open(Screen.Work("search", query = listQuery)) }) {
                            Text(stringResource(R.string.hub_search_all, listQuery))
                        }
                    }
                    items(results.take(limit), key = { it.runId }) { hit ->
                        val name = titles[hit.conversationId.toString()].orEmpty()
                        val subtitle = listOf(name, context.roleLabel(hit.role), hit.source.uppercase(),
                            requestTime.format(Instant.ofEpochMilli(hit.createdAt))).filter(String::isNotBlank).joinToString(" · ")
                        HubRow(Glyphs.Context, hit.title, subtitle) {
                            problem = 0
                            if (!comparing && open != null) {
                                open(Screen.Work("context", hit.conversationId.toString(), "request", hit.anchor, hit.runId, requestQuery))
                            } else current = RequestRef(hit.conversationId, hit.runId)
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
private fun ContextMenu(actions: Map<Int, () -> Unit>, count: Int = 0) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton({ expanded = true }, modifier = Modifier.testTag("context_more")) {
            TitleGlyph(Glyphs.Actions, stringResource(R.string.more_options))
        }
        DropdownMenu(expanded, { expanded = false }) {
            for ((label, action) in actions) {
                DropdownMenuItem(
                    text = { Text(if (label == R.string.wc_active) stringResource(label, count) else stringResource(label)) },
                    onClick = { expanded = false; action() },
                    modifier = if (label == R.string.wc_settings) Modifier.testTag("context_settings") else Modifier,
                )
            }
        }
    }
}

private fun Context.readingTitle(title: String) = when (title) {
    "USER" -> getString(R.string.work_user)
    "ASSISTANT", "MODEL" -> getString(R.string.prompt_layout_role_assistant)
    "SYSTEM" -> getString(R.string.assistant_page_system_prompt)
    "TOOLS", "FUNCTIONS" -> getString(R.string.journal_reconstruction_tools)
    "TOOL" -> getString(R.string.chat_message_tool_call_title)
    else -> title
}

private fun Context.readingView(request: RecordedRequest) = request.copy(parts = request.parts.map { part ->
    val role = readingTitle(part.title)
    val board = part.board ?: return@map part.copy(title = role)
    val title = when (board.kind) {
        ReadingSection.Board.Kind.DIRECTORY -> getString(R.string.wc_directory)
        ReadingSection.Board.Kind.WITHDRAWN -> getString(R.string.wc_withdrawn)
        ReadingSection.Board.Kind.ENTRY, ReadingSection.Board.Kind.UPDATED -> {
            val source = part.sources.single()
            val number = board.number.takeIf(String::isNotBlank)?.plus(" ").orEmpty()
            val author = if (board.author == "user") getString(R.string.work_user) else board.author
            val label = if (board.kind == ReadingSection.Board.Kind.UPDATED) R.string.wc_updated else R.string.hub_messages
            listOf(getString(label), number + source.title, author).filter(String::isNotBlank).joinToString(" · ")
        }
    }
    part.copy(title = "$role · $title")
})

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
    return "$category · ${if (link.kind == "history") LocalContext.current.readingTitle(title) else title}"
}

@Composable
private fun RecordedRequestView(
    request: RecordedRequest,
    baseline: RequestRef?,
    query: String,
    owner: String,
    count: Int,
    onBack: (() -> Unit)?,
    onRecords: () -> Unit,
    onManage: () -> Unit,
    onSelect: (Long) -> Unit,
    onCompare: () -> Unit,
    onSource: (Uuid, String) -> Unit,
    onEdit: (ReadingSource) -> Unit,
    onOpenChat: () -> Unit,
) {
    val context = LocalContext.current
    val record = request.record
    val ownerId = request.conversationId
    val view = remember(context, request) { context.readingView(request) }
    val labels = buildList {
        add(R.string.wc_read)
        if (request.raw.isNotBlank()) add(R.string.wc_raw)
        if (request.omitted.isNotEmpty()) add(R.string.wc_unused)
        add(R.string.wc_compare)
    }
    var mode by rememberSaveable { mutableIntStateOf(if (baseline != null) R.string.wc_compare else R.string.wc_read) }
    var searching by rememberSaveable { mutableStateOf(query.isNotBlank()) }
    var search by rememberSaveable { mutableStateOf(query) }
    fun toggleSearch() {
        searching = !searching
        if (!searching) search = ""
    }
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
                val before = readRecordedRequest(baseline.id, baseline.run, baseline.sequence)?.let(context::readingView)
                comparison = before?.let { compareRequests(it, view) }
                changed = if (before == null) emptyList() else changedSources(before, request)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { comparison = null }
            finally { computing = false }
        }
    }
    request.cliVersion?.let { AgyFirstNotice(it) }
    val name = record.entries.firstOrNull { it.kind == "message" }?.title.orEmpty()
        .ifBlank { owner.ifBlank { context.getString(R.string.chat_page_context_records) } }
    val role = remember(request, context) {
        val fromRecord = if (record.role.startsWith("expert:")) request.parts.asSequence().flatMap { it.sources }
            .firstOrNull { it.link.origin == "role/${record.role}" }?.title else null
        fromRecord?.takeIf(String::isNotBlank) ?: context.roleLabel(record.role)
    }
    val subtitle = listOf(owner.takeIf { it != name }.orEmpty(), role,
        record.source.uppercase(), requestTime.format(Instant.ofEpochMilli(record.createdAt))).filter(String::isNotBlank).joinToString(" · ")
    WorkHeading(name, subtitle, onBack = if (searching && query.isBlank()) ::toggleSearch else onBack, onSearch = ::toggleSearch) {
        ContextMenu(buildMap {
            put(R.string.wp_open_chat, onOpenChat)
            put(R.string.wc_all_records, onRecords)
            if (request.raw.isNotBlank() && request.raw.length <= 200_000) {
                put(R.string.wc_copy_raw) { context.writeClipboardText(request.raw) }
            }
            put(R.string.wc_export) { exporter.launch("request-${record.createdAt}.json") }
            if (count > 0) put(R.string.wc_active, onManage)
        }, count)
    }
    ConnectedChoiceButtons(labels, mode, onSelect = {
        if (it == R.string.wc_compare && baseline == null) onCompare() else mode = it
    }, minHeight = 36.dp) { label, selected -> ConnectedChoiceLabel(stringResource(label), selected) }
    if (request.available.size > 1) Row(Modifier.horizontalScroll(rememberScrollState())) {
        request.available.forEachIndexed { i, item ->
            TextButton({ onSelect(item.sequence) }, enabled = item != request.entry) { Text("#${i + 1}  ${item.title}") }
        }
    }
    if (request.partial || record.failed) Text(
        stringResource(when (request.entry?.kind) {
            "acp" -> R.string.journal_reconstruction_acp
            "request_delta" -> R.string.ctx_request_delta
            "request_part" -> R.string.ctx_request_part
            else -> R.string.journal_missing
        }),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (mode == R.string.wc_read || mode == R.string.wc_raw) {
        RequestBody(view, mode == R.string.wc_raw, searching, search, { search = it }, onSource, onEdit)
        return
    }
    if (searching) OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth(), singleLine = true,
        placeholder = { Text(stringResource(R.string.journal_search)) })
    fun matches(value: String) = search.isBlank() || value.contains(search, ignoreCase = true)
    key(mode, search) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when (mode) {
                R.string.wc_unused -> {
                    val omitted = request.omitted.filter { matches(it.title) || matches(it.source) }
                    if (omitted.isEmpty()) item { Text(stringResource(R.string.workspace_find_none)) }
                    items(omitted) { item ->
                        val fields = item.title.split(" · ", limit = 3)
                        val reason = omissionLabel(item.kind, fields.getOrNull(1))
                        Text(fields.last(), style = MaterialTheme.typography.titleSmall)
                        Text(reason.orEmpty(), style = MaterialTheme.typography.bodySmall)
                        if ('/' in item.source || item.source == "library") TextButton({ onSource(ownerId, item.source) }) {
                            Text(stringResource(R.string.ctx_source))
                        }
                    }
                }
                else -> {
                    if (computing) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    else {
                        val body = comparison
                        items(changed.filter { matches(it.source.title) || matches(it.source.text) }) { change ->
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
                                if (blocks.isEmpty()) item { Text(stringResource(R.string.workspace_find_none)) }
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
private fun SourceActions(
    source: ReadingSource,
    request: RecordedRequest,
    onSource: (Uuid, String) -> Unit,
    onEdit: (ReadingSource) -> Unit,
    initiallyOpen: Boolean = false,
    heading: String? = null,
) {
    var expanded by rememberSaveable(source.link.key) { mutableStateOf(initiallyOpen) }
    val label = heading ?: source.label()
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().clickable { expanded = !expanded }.heightIn(min = 36.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, Modifier.weight(1f), style = if (heading == null) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary)
            GlyphIcon(if (expanded) Glyphs.Collapse else Glyphs.Expand,
                stringResource(if (expanded) R.string.chain_of_thought_collapse else R.string.code_block_expand), size = 16.dp)
        }
        if (expanded) FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton({ onSource(request.conversationId, source.link.origin) }) { Text(stringResource(R.string.ctx_source)) }
            if (request.record.role != "compression") TextButton({ onEdit(source) }) {
                val existing = ContextJournal.policy(request.conversationId, request.record.role).temporary[source.link.key]
                Text(stringResource(if (existing == null) R.string.wc_replace else R.string.wc_edit_rule))
            }
        }
    }
}

@Composable
private fun RequestBody(
    request: RecordedRequest,
    raw: Boolean,
    searching: Boolean,
    query: String,
    onQuery: (String) -> Unit,
    onSource: (Uuid, String) -> Unit,
    onEdit: (ReadingSource) -> Unit,
) {
    val context = LocalContext.current
    val tag = if (raw) "context_raw" else "context_read"
    val document = if (searching || raw) remember(request, raw) { RequestText(request, raw) } else null
    val hit = if (searching) textSearchField(document?.text, query, onQuery, tag) else null
    if (document != null && (raw || query.isNotBlank())) {
        val related = remember(document, hit) { if (hit == null) emptyList() else document.sourcesAt(hit) }
        if (related.isNotEmpty()) Column(Modifier.heightIn(max = 124.dp).verticalScroll(rememberScrollState())) {
            for (source in related) key(source.link.key) {
                SourceActions(source, request, onSource, onEdit, initiallyOpen = related.size == 1)
            }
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
            val inlineSource = if (part.board != null) part.sources.singleOrNull() else null
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val usage = part.tokens?.let { " · ≈ $it Token" }.orEmpty()
                    val heading = "${index + 1}  ${part.title}$usage"
                    if (inlineSource != null) Box(Modifier.weight(1f)) {
                        SourceActions(inlineSource, request, onSource, onEdit, heading = heading)
                    } else Text(heading, Modifier.weight(1f).padding(vertical = 6.dp), color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.labelLarge)
                    if (part.body.isNotEmpty() && part.body.length <= 200_000) IconButton({ context.writeClipboardText(part.body) }) {
                        GlyphIcon(Glyphs.Copy, stringResource(R.string.copy))
                    }
                }
            }
            if (inlineSource == null) items(part.sources) { SourceActions(it, request, onSource, onEdit) }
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
private fun ColumnScope.TemporaryEditor(
    selection: TemporarySelection,
    chat: ChatService,
    conversations: ConversationRepository,
    busy: Boolean,
    owner: String,
    onBack: () -> Unit,
    onModified: (Boolean) -> Unit,
    onSave: (TemporaryContext, Set<String>, ContextPolicy) -> Unit,
) {
    val context = LocalContext.current
    val rule = selection.rule
    val previous = remember(selection) { ContextJournal.policy(selection.conversationId, selection.role) }
    val changed by ContextJournal.changedSources.collectAsState()
    val latest = changed[selection]
    var showDiff by remember { mutableStateOf(false) }
    var showOriginal by remember { mutableStateOf(false) }
    var selectRoles by remember { mutableStateOf(false) }
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    val initial = rule.replacement ?: rule.original
    val field = remember { TextFieldState(initial, TextRange.Zero) }
    var others by remember { mutableStateOf(emptySet<String>()) }
    var confirm by remember { mutableStateOf<TemporaryContext?>(null) }
    val textModified by remember { derivedStateOf { !initial.contentEquals(field.text) } }
    val modified = textModified || others.isNotEmpty()
    LaunchedEffect(modified) { onModified(modified) }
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
        }
    }
    val otherRoles = remember(roles) { roles - selection.role }
    fun toggleSearch() {
        searching = !searching
        if (!searching) query = ""
    }
    fun applyRule(replacement: String?) {
        val updated = rule.copy(replacement = replacement)
        if (others.any { selection.key in ContextJournal.policy(selection.conversationId, it).temporary }) confirm = updated
        else onSave(updated, others, previous)
    }
    WorkHeading(
        stringResource(R.string.wc_editor),
        subtitle = listOf(owner, roles[selection.role] ?: context.roleLabel(selection.role)).filter(String::isNotBlank).joinToString(" · "),
        onBack = if (searching) ::toggleSearch else onBack,
        onSearch = ::toggleSearch,
    )
    Column(Modifier.fillMaxWidth().heightIn(max = 150.dp).verticalScroll(rememberScrollState())) {
        Text(context.readingTitle(rule.title), style = MaterialTheme.typography.titleSmall)
        Text(stringResource(R.string.wc_until), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (rule.replacement == null) Text(stringResource(R.string.wc_excluded), style = MaterialTheme.typography.labelMedium)
        if (textModified || rule.replacement != rule.original || latest != null) FlowRow {
            if (textModified || rule.replacement != rule.original) TextButton({ showOriginal = true }) {
                Text(stringResource(R.string.tablet_original_text))
            }
            if (latest != null) TextButton({ showDiff = true }) { Text(stringResource(R.string.wc_latest)) }
        }
        if (otherRoles.isNotEmpty()) TextButton({ selectRoles = true }) {
            Text(stringResource(R.string.wc_selection) + if (others.isEmpty()) "" else " · " + others.mapNotNull(roles::get).joinToString())
        }
    }
    val hit = if (searching) textSearchField(field.text.toString(), query, { query = it }, "temporary") else null
    WorkspaceMarkdownEditor(
        state = field, markdown = false, readOnly = busy, showToolbar = false,
        modifier = Modifier.fillMaxWidth().weight(1f),
        reveal = hit?.let { TextRange(it, it + query.length) },
    )
    FlowRow(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton({ applyRule(null) }, enabled = !busy) { Text(stringResource(R.string.wc_exclude)) }
        Button({ applyRule(field.text.toString()) }, enabled = !busy && field.text.isNotBlank(), modifier = Modifier.testTag("temporary_save")) {
            Text(stringResource(R.string.wc_apply))
        }
    }
    if (selectRoles) AlertDialog(
        onDismissRequest = { selectRoles = false },
        title = { Text(stringResource(R.string.wc_selection)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                for ((key, label) in otherRoles) {
                    Row(
                        Modifier.fillMaxWidth().clickable { others = if (key in others) others - key else others + key },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(key in others, onCheckedChange = null)
                        Text(label)
                    }
                }
            }
        },
        confirmButton = { TextButton({ selectRoles = false }) { Text(stringResource(R.string.collab_done)) } },
    )
    if (showOriginal) AlertDialog(
        onDismissRequest = { showOriginal = false },
        title = { Text(stringResource(R.string.tuiqiao_original)) },
        text = { MatchedText(rule.original, "", null, "temporary_original") },
        confirmButton = { TextButton({ showOriginal = false }) { Text(stringResource(R.string.collab_done)) } },
    )
    if (showDiff && latest != null) OriginalChanges(rule, latest) { showDiff = false }
    confirm?.let { updated ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(stringResource(R.string.wc_replace_rules)) },
            text = { Text(others.mapNotNull(roles::get).joinToString()) },
            dismissButton = { TextButton({ confirm = null }) { Text(stringResource(R.string.cancel)) } },
            confirmButton = {
                TextButton({ confirm = null; onSave(updated, others, previous) }) {
                    Text(stringResource(if (updated.replacement == null) R.string.wc_exclude else R.string.wc_apply))
                }
            },
        )
    }
}

@Composable
private fun OriginalChanges(rule: TemporaryContext, latest: String, close: () -> Unit) {
    val diff by produceState<String?>(null, rule, latest) {
        value = withContext(Dispatchers.Default) { generateUnifiedDiff(rule.original, latest, rule.title) ?: latest }
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.wc_latest)) },
        text = { MatchedText(diff, "", null, "temporary_diff") },
        confirmButton = { TextButton(close) { Text(stringResource(R.string.collab_done)) } },
    )
}

@Composable
private fun TemporaryList(
    titles: Map<String, String>,
    changes: Long,
    busy: Boolean,
    onBack: () -> Unit,
    onEdit: (TemporarySelection) -> Unit,
    onRemove: (List<TemporarySelection>) -> Unit,
) {
    val context = LocalContext.current
    var query by rememberSaveable { mutableStateOf("") }
    var confirm by remember { mutableStateOf<List<TemporarySelection>?>(null) }
    var comparing by remember { mutableStateOf<TemporarySelection?>(null) }
    val changed by ContextJournal.changedSources.collectAsState()
    val total by ContextJournal.overrideCount.collectAsState()
    val selections = remember(changes, query, titles) {
        ContextJournal.overrides().filter {
            if (it.conversationId.toString() !in titles) return@filter false
            query.isBlank() || listOf(titles[it.conversationId.toString()].orEmpty(), context.roleLabel(it.role),
                it.rule.title, it.rule.origin, it.key).any { text -> text.contains(query, true) }
        }
    }
    WorkHeading(stringResource(R.string.wc_active, total), onBack = onBack, search = false)
    OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
        placeholder = { Text(stringResource(R.string.wc_filter)) })
    if (selections.size > 1) TextButton({ confirm = selections }, enabled = !busy) {
        Text(stringResource(R.string.wc_cancel_all, selections.size))
    }
    LazyColumn(Modifier.fillMaxSize()) {
        if (selections.isEmpty()) item {
            Text(stringResource(if (query.isNotBlank()) R.string.workspace_find_none else R.string.wc_no_rules),
                Modifier.padding(vertical = 18.dp))
        }
        items(selections) { item ->
            Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
                Text(titles[item.conversationId.toString()].orEmpty() + " · " + context.roleLabel(item.role),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                Text(context.readingTitle(item.rule.title), style = MaterialTheme.typography.titleSmall)
                if (item in changed) TextButton({ comparing = item }, enabled = !busy) {
                    Text(stringResource(R.string.wc_latest))
                }
                Text(item.rule.replacement ?: stringResource(R.string.wc_excluded), maxLines = 4, overflow = TextOverflow.Ellipsis)
                FlowRow {
                    TextButton({ onEdit(item) }, enabled = !busy) { Text(stringResource(R.string.edit)) }
                    TextButton({ confirm = listOf(item) }, enabled = !busy) { Text(stringResource(R.string.wc_undo)) }
                }
            }
        }
    }
    comparing?.let { item ->
        changed[item]?.let { latest -> OriginalChanges(item.rule, latest) { comparing = null } }
    }
    confirm?.let { selected ->
        val label = if (selected.size == 1) stringResource(R.string.wc_undo) else stringResource(R.string.wc_cancel_all, selected.size)
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(label) },
            text = { Text(stringResource(R.string.wc_cancel_hint)) },
            dismissButton = { TextButton({ confirm = null }) { Text(stringResource(R.string.cancel)) } },
            confirmButton = { TextButton({ confirm = null; onRemove(selected) }) { Text(label) } },
        )
    }
}
