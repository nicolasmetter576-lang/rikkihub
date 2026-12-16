package me.rerere.rikkihub.ui.pages.vault

import android.content.Intent
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import coil3.compose.AsyncImage
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.vault.*
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.Checkbox
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.ImagePreviewDialog
import me.rerere.rikkihub.ui.components.ui.SearchableText
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceMarkdownEditor
import me.rerere.rikkihub.ui.pages.work.HubRow
import me.rerere.rikkihub.ui.pages.work.LocalWorkLeaveGuard
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.ui.theme.ReadingScene
import me.rerere.rikkihub.utils.fileSizeToString
import me.rerere.rikkihub.utils.toLocalDateTime
import org.koin.compose.koinInject
import java.io.File
import java.time.Instant

@Composable
internal fun WorkVaultPage(route: Screen.Work, open: (Screen.Work) -> Unit, onBack: () -> Unit) {
    val vault = koinInject<WorkVault>()
    val state by vault.state.collectAsStateWithLifecycle()
    val failure by vault.failure.collectAsStateWithLifecycle()
    if (failure) {
        Text(stringResource(R.string.work_error), Modifier.padding(12.dp))
        return
    }
    val progress by vault.transfer.progress.collectAsStateWithLifecycle()
    val entry = state.entries.find { it.id == route.id && route.target == "entry" }
    val project = route.id.takeIf { route.target == "project" }
    val task = route.id.takeIf { route.target == "task" }
    val trash = route.target == "trash"
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    var dialog by rememberSaveable(route) { mutableStateOf<Int?>(null) }
    var busy by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var selection by remember(route) { mutableStateOf<Set<String>?>(null) }
    val selected = selection?.let { ids -> state.entries.filter { it.id in ids } } ?: listOfNotNull(entry)
    val parent = entry?.takeIf { it.folder }?.id
    fun show(id: String?, version: String? = null) =
        open(route.copy(target = id?.let { "entry" }, id = id, extra = version, query = ""))

    fun run(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                action()
                dialog = null
                selection = null
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                toaster.show(context.getString(R.string.vault_error), ToastType.Error)
            } finally {
                busy = false
            }
        }
    }

    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) run {
            withContext(Dispatchers.IO) {
                for (uri in uris) {
                    val resolver = context.contentResolver
                    val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                        if (it.moveToFirst()) it.getString(0) else null
                    } ?: "document"
                    checkNotNull(resolver.openInputStream(uri)).use {
                        vault.importFile(parent, name, "device", it, project, task)
                    }
                }
            }
            toaster.show(context.getString(R.string.work_saved), ToastType.Success)
        }
    }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        if (uri != null && entry != null) run {
            withContext(Dispatchers.IO) {
                checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use {
                    vault.exportFile(entry.id, route.extra, it)
                }
            }
            toaster.show(context.getString(R.string.work_saved), ToastType.Success)
        }
    }

    if (route.target == "entry" && (entry == null || !state.visible(entry))) {
        TextButton(onClick = onBack) { Text(stringResource(R.string.work_empty)) }
        return
    }

    @Composable fun action(label: Int, click: () -> Unit = { dialog = label }) {
        DropdownMenuItem(text = { Text(stringResource(label)) }, onClick = { menu = false; click() })
    }

    @Composable fun more() {
        Box {
            IconButton(onClick = { menu = true }, modifier = Modifier.testTag("vault_more")) {
                GlyphIcon(Glyphs.Actions, stringResource(R.string.more_options))
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                if (entry != null) {
                    if (route.extra == null) {
                        action(R.string.vault_projects)
                        action(R.string.vault_links)
                        action(R.string.vault_permissions)
                        action(R.string.workspace_device_files_move_rename)
                    }
                    if (!entry.folder) {
                        action(R.string.common_export) { exporter.launch(entry.name) }
                        action(R.string.common_share) { run { share(vault, entry, route.extra, true) } }
                        action(R.string.file_manager_open_with) { run { share(vault, entry, route.extra, false) } }
                    }
                    if (route.extra == null) action(R.string.common_delete)
                }
                if (entry?.folder != false) {
                    action(R.string.vault_select) { selection = emptySet() }
                    action(R.string.file_manager_import_files) { importer.launch(arrayOf("*/*")) }
                    action(R.string.vault_sync) {
                        vault.transfer.submit(context.getString(R.string.vault_sync)) { vault.transfer.refresh() }
                    }
                    action(R.string.vault_legacy) { open(Screen.Work("runs", route.conversationId, target = "documents")) }
                    action(R.string.vault_trash) { open(Screen.Work("vault", target = "trash")) }
                    action(R.string.vault_space)
                    action(R.string.vault_backup)
                }
            }
        }
    }

    BackHandler(selection != null) { selection = null }
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp).testTag("work_vault")) {
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        progress?.let { p ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (p.failed) stringResource(R.string.vault_error) else p.path + " · " + p.bytes.fileSizeToString(),
                    Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                    color = if (p.failed) MaterialTheme.colorScheme.error else LocalContentColor.current,
                    maxLines = 3, overflow = TextOverflow.Ellipsis)
                if (!p.failed) TextButton(onClick = { vault.transfer.pause(!p.paused) }) {
                    Text(stringResource(if (p.paused) R.string.vault_resume else R.string.vault_pause))
                }
                TextButton(onClick = { vault.transfer.cancel() }) { Text(stringResource(R.string.common_cancel)) }
            }
        }
        when {
            trash -> VaultTrash(vault, state, ::run)
            entry != null && !entry.folder -> {
                val version = if (route.extra == null) entry.version() else entry.versions.firstOrNull { it.id == route.extra }
                if (version == null) TextButton(onClick = { show(entry.id) }) { Text(stringResource(R.string.vault_missing)) }
                else VaultDocument(vault, entry, version, route.extra != null, route.query, ::run,
                    onProject = { dialog = R.string.vault_project },
                    onLinks = { dialog = R.string.vault_links },
                    onHistory = { dialog = R.string.vault_versions },
                    external = { run { share(vault, entry, version.id, false) } },
                    more = { more() },
                )
            }
            else -> {
                val projects by vault.projects.state.collectAsStateWithLifecycle()
                val linked = remember(state, project, task, projects.tasks) {
                    if (project == null && task == null) emptyList() else {
                        val ids = projects.tasks.filter { it.projectId == project }.mapTo(hashSetOf()) { it.id }
                        state.entries.filter { e -> state.visible(e) && state.ancestors(e.id).any { a ->
                            project in a.projectIds || task in a.taskIds || a.taskIds.any { it in ids }
                        } }
                    }
                }
                val title = entry?.let { state.path(it.id) } ?: projects.projects.find { it.id == project }?.name ?:
                    projects.tasks.find { it.id == task }?.name ?: stringResource(R.string.work_documents)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (selection != null) {
                        TextButton(onClick = { selection = null }) { Text(stringResource(R.string.cancel)) }
                    } else {
                        IconButton(onClick = { dialog = R.string.file_manager_new }, modifier = Modifier.testTag("vault_create")) {
                            GlyphIcon(Glyphs.AddReference, stringResource(R.string.file_manager_new))
                        }
                        TextButton(onClick = { dialog = R.string.vault_collect }) { Text(stringResource(R.string.vault_collect)) }
                        more()
                    }
                }
                val entries = remember(state, linked, project, task, parent) {
                    (if (project != null || task != null) linked else state.entries.filter {
                        it.parentId == parent && !it.trashed
                    }).filter { !it.archived }.sortedWith(compareByDescending<VaultEntry> { it.pinned }
                        .thenByDescending { it.folder }.thenByDescending { it.modifiedAt })
                }
                if (selection != null) Row(Modifier.horizontalScroll(rememberScrollState())) {
                    TextButton(onClick = {
                        selection = if (selection?.size == entries.size) emptySet() else entries.mapTo(hashSetOf()) { it.id }
                    }) { Text(stringResource(R.string.file_manager_select_all)) }
                    if (!selection.isNullOrEmpty()) {
                        TextButton(onClick = { dialog = R.string.vault_project }) { Text(stringResource(R.string.vault_project)) }
                        TextButton(onClick = { dialog = R.string.vault_projects }) { Text(stringResource(R.string.vault_projects)) }
                        TextButton(onClick = { dialog = R.string.common_delete }) { Text(stringResource(R.string.common_delete)) }
                    }
                }
                if (parent != null) Row {
                    TextButton(onClick = { dialog = R.string.vault_project }) { Text(stringResource(R.string.vault_project)) }
                    TextButton(onClick = { dialog = R.string.vault_links }) { Text(stringResource(R.string.vault_links)) }
                }
                LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                    items(entries, key = { it.id }) { e ->
                        val version = e.versions.lastOrNull()
                        val subtitle = e.links.firstOrNull { it.pending }?.let { statusLabel(it) }
                            ?: version?.let { "v${e.versions.size} · ${it.size.fileSizeToString()} · " +
                                Instant.ofEpochMilli(e.modifiedAt).toLocalDateTime() }
                            ?: "${state.entries.count { it.parentId == e.id && !it.trashed }} " + stringResource(R.string.vault_files)
                        HubRow(if (e.folder) Glyphs.Extensions else Glyphs.File, e.name, subtitle,
                            trailing = {
                                if (selection != null) Checkbox(e.id in selection.orEmpty(), null)
                                else GlyphIcon(Glyphs.Forward, null, size = 16.dp)
                            },
                        ) {
                            val chosen = selection
                            if (chosen == null) show(e.id)
                            else selection = if (e.id in chosen) chosen - e.id else chosen + e.id
                        }
                    }
                    if (entries.isEmpty()) item {
                        Text(stringResource(R.string.file_manager_empty), Modifier.padding(vertical = 12.dp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (entry == null && project == null && task == null) {
                            HubRow(Glyphs.Notes, stringResource(R.string.vault_legacy)) {
                                open(Screen.Work("runs", route.conversationId, target = "documents"))
                            }
                        }
                    }
                }
            }
        }
    }

    fun close() { if (!busy) dialog = null }
    val modal = dialog ?: return
    if (selected.isEmpty() && modal in listOf(R.string.vault_projects, R.string.vault_project, R.string.common_delete)) {
        LaunchedEffect(Unit) { dialog = null; selection = null }
        return
    }
    when (modal) {
        R.string.file_manager_new -> {
            var name by rememberSaveable { mutableStateOf("") }
            var content by rememberSaveable(stateSaver = androidx.compose.runtime.saveable.Saver<String, String>(
                save = { it.takeIf { value -> value.length <= 128 * 1024 } }, restore = { it },
            )) { mutableStateOf("") }
            var folder by rememberSaveable { mutableStateOf(false) }
            VaultDialog(modal, ::close, confirm = {
                run {
                    val item = vault.create(parent, name.trim(), if (folder) null else content, project, task)
                    show(item.id)
                }
            }) {
                VaultCheck(stringResource(R.string.workspace_device_files_new_folder), folder) { folder = it }
                VaultField(R.string.workspace_page_name, name) { name = it }
                if (!folder) VaultField(R.string.work_result, content, lines = 5) { content = it }
            }
        }
        R.string.vault_collect -> WorkspacePicker(vault, parent, emptyList(), null, project, task, ::close, device = {
            close()
            importer.launch(arrayOf("*/*"))
        })
        R.string.vault_project -> WorkspacePicker(vault, parent, selected, route.extra, project, task, ::close)
        R.string.vault_links -> VaultConnections(vault, entry!!, ::run, ::close)
        R.string.vault_projects -> Association(vault, selected, ::run, ::close)
        R.string.vault_permissions -> Permissions(vault, entry!!, ::run, ::close)
        R.string.vault_versions -> Versions(vault, entry!!, ::run, ::close) { id -> close(); show(entry.id, id) }
        R.string.vault_space -> SpaceDialog(vault, ::run, ::close)
        R.string.vault_backup -> BackupDialog(vault, parent, project, ::run, ::close)
        R.string.workspace_device_files_move_rename -> {
            val item = checkNotNull(entry)
            var name by remember { mutableStateOf(item.name) }
            var destination by remember { mutableStateOf(item.parentId) }
            VaultDialog(modal, ::close, confirm = { run { vault.move(item.id, destination, name.trim()) } }) {
                VaultField(R.string.workspace_page_name, name) { name = it }
                VaultChoice(stringResource(R.string.work_documents), destination == null) { destination = null }
                state.entries.filter { it.folder && state.visible(it) && state.ancestors(it.id).none { e -> e.id == item.id } }.forEach {
                    VaultChoice(state.path(it.id), it.id == destination) { destination = it.id }
                }
            }
        }
        R.string.common_delete -> VaultDialog(modal, ::close, confirm = {
            run {
                selected.forEach { vault.trash(it.id, true) }
                if (selection == null) onBack()
            }
        }) {
            selected.forEach { e ->
                Text(e.name)
                e.links.filter { it.propagateDelete }.forEach {
                    Text(stringResource(R.string.vault_propagate) + " · " + it.path, color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

private suspend fun share(vault: WorkVault, entry: VaultEntry, version: String?, send: Boolean) {
    val context = vault.context
    val uri = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "vault-share/${entry.version(version).id}")
        check(dir.isDirectory || dir.mkdirs())
        val file = File(dir, entry.name)
        file.outputStream().use { vault.exportFile(entry.id, version, it) }
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    }
    val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(entry.name.substringAfterLast('.').lowercase()) ?: "*/*"
    val intent = if (send) Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
        else Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
    context.startActivity(Intent.createChooser(intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

internal typealias VaultAction = (suspend () -> Unit) -> Unit

@Composable
internal fun VaultDialog(
    title: Int,
    close: () -> Unit,
    confirm: (() -> Unit)? = null,
    body: @Composable ColumnScope.() -> Unit,
) {
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(title)) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                body()
            }
        },
        confirmButton = {
            TextButton(onClick = confirm ?: close) { Text(stringResource(R.string.common_confirm)) }
        },
        dismissButton = if (confirm == null) null else {
            { TextButton(onClick = close) { Text(stringResource(R.string.common_cancel)) } }
        },
    )
}

@Composable
internal fun VaultField(label: Int, value: String, lines: Int = 1, change: (String) -> Unit) {
    OutlinedTextField(value, change, Modifier.fillMaxWidth(), label = { Text(stringResource(label)) },
        singleLine = lines == 1, minLines = lines, maxLines = if (lines == 1) 1 else lines + 4)
}

@Composable
internal fun VaultChoice(name: String, selected: Boolean, click: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = click).heightIn(min = 36.dp),
        verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, null)
        Text(name, Modifier.weight(1f).padding(start = 9.dp), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun VaultCheck(name: String, selected: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { change(!selected) }.heightIn(min = 36.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox(selected, null)
        Text(name, Modifier.weight(1f).padding(start = 9.dp), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun statusLabel(link: VaultLink): String = stringResource(when (link.status) {
    LinkStatus.CONFLICT -> R.string.vault_conflict
    LinkStatus.OFFLINE -> R.string.vault_offline
    LinkStatus.MISSING -> R.string.vault_missing
    LinkStatus.PENDING -> if (link.mode == VaultMode.ORIGINAL) R.string.vault_write_back else R.string.vault_pending
    LinkStatus.REVIEW -> R.string.vault_review
    LinkStatus.SYNCED -> when (link.mode) {
        VaultMode.COPY -> R.string.vault_local
        VaultMode.ONCE -> R.string.vault_sent
        else -> R.string.vault_linked
    }
})

private class Draft(val versionId: String, val start: Long, val end: Long, val text: TextFieldState) {
    companion object {
        val saver = listSaver<Draft?, Any>(
            save = { draft ->
                if (draft == null || draft.text.text.length > 128 * 1024) emptyList()
                else listOf(draft.versionId, draft.start, draft.end, draft.text.text.toString())
            },
            restore = { Draft(it[0] as String, it[1] as Long, it[2] as Long, TextFieldState(it[3] as String)) },
        )
    }
}

@Composable
private fun ColumnScope.VaultDocument(
    vault: WorkVault, entry: VaultEntry, version: VaultVersion, fixed: Boolean, initialQuery: String,
    run: VaultAction, onProject: () -> Unit, onLinks: () -> Unit, onHistory: () -> Unit, external: () -> Unit,
    more: @Composable () -> Unit,
) {
    val sourceOffset = if (fixed && initialQuery.startsWith("@byte:")) {
        initialQuery.removePrefix("@byte:").toLongOrNull()?.takeIf { it in 0L..version.size }
    } else null
    var offset by rememberSaveable(entry.id, initialQuery) {
        mutableLongStateOf(sourceOffset ?: if (initialQuery.isBlank()) 0L else -1L)
    }
    var query by rememberSaveable(version.id) { mutableStateOf(if (sourceOffset != null) "" else initialQuery) }
    var editing by rememberSaveable(entry.id, stateSaver = Draft.saver) { mutableStateOf<Draft?>(null) }
    val guard = LocalWorkLeaveGuard.current
    var discard by remember { mutableStateOf<(() -> Unit)?>(null) }
    var page by remember(version.id, offset) { mutableStateOf<VaultSlice?>(null) }
    var unavailable by remember(version.id, offset) { mutableStateOf(false) }
    val context = LocalContext.current
    val toaster = LocalToaster.current
    LaunchedEffect(version.id, offset) {
        try {
            if (offset == -1L) {
                val match = vault.findText(version, initialQuery)
                offset = ((match ?: 0L) - 8192L).coerceAtLeast(0)
            } else {
                page = vault.slice(version, offset.coerceAtMost(version.size))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            unavailable = true
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(entry.name, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.titleMedium)
        TextButton(onClick = onHistory, enabled = editing == null) {
            Text("v${entry.versions.indexOf(version) + 1} · " + stringResource(R.string.vault_versions))
        }
        if (editing == null) more()
    }
    val draft = editing
    val editor = draft?.text
    val loaded = page
    fun closeEditor(proceed: () -> Unit = {}) {
        if (editor != null && editor.text.toString() != loaded?.text) discard = proceed
        else {
            editing = null
            proceed()
        }
    }
    if (draft != null) {
        val leave by rememberUpdatedState<(()->Unit) -> Unit> { proceed -> closeEditor(proceed) }
        DisposableEffect(guard, draft) {
            val action: (() -> Unit) -> Unit = { proceed -> leave(proceed) }
            guard.beforeLeave = action
            onDispose { if (guard.beforeLeave === action) guard.beforeLeave = null }
        }
        BackHandler { closeEditor() }
    }
    discard?.let { proceed ->
        VaultDialog(R.string.work_unsaved, { discard = null }, confirm = {
            editing = null
            discard = null
            proceed()
        }) { Text(entry.name) }
    }
    val location = entry.links.firstOrNull { !fixed && it.mode == VaultMode.ORIGINAL }
    val description = if (location != null) stringResource(R.string.vault_original) + " · " + location.path
        else stringResource(R.string.vault_local)
    Text(description + " · " + version.size.fileSizeToString(), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (editor != null) {
        val same = loaded != null && draft.versionId == version.id && draft.start == loaded.start && draft.end == loaded.end
        if (!same && loaded != null) Text(stringResource(R.string.work_conflict), color = MaterialTheme.colorScheme.error)
        Row {
            TextButton(onClick = { closeEditor() }) { Text(stringResource(R.string.cancel)) }
            TextButton(enabled = same && editor.text.toString() != loaded.text,
                onClick = {
                    if (loaded != null) run {
                        vault.save(entry.id, draft.versionId, loaded, editor.text.toString())
                        editing = null
                        toaster.show(context.getString(R.string.work_saved), ToastType.Success)
                    }
                }) { Text(stringResource(R.string.common_save)) }
        }
        WorkspaceMarkdownEditor(editor, markdown = entry.name.endsWith(".md", true), modifier = Modifier.weight(1f))
        return
    }
    Row(Modifier.horizontalScroll(rememberScrollState())) {
        if (loaded != null && !fixed) TextButton(onClick = {
            guard.leave {
                editing = Draft(version.id, loaded.start, loaded.end, TextFieldState(loaded.text))
            }
        }, modifier = Modifier.testTag("vault_edit")) { Text(stringResource(R.string.edit)) }
        TextButton(onClick = onProject) { Text(stringResource(R.string.vault_project)) }
        if (!fixed) TextButton(onClick = onLinks) { Text(stringResource(R.string.vault_links) + " · " + entry.links.size) }
    }
    if (!fixed) entry.links.firstOrNull { it.pending }?.let {
        Text(statusLabel(it) + " · " + it.path, Modifier.fillMaxWidth().clickable(onClick = onLinks).padding(vertical = 6.dp),
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelLarge)
    }
    when {
        loaded != null -> {
            if (loaded.truncated) Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { offset = (loaded.start - 65536).coerceAtLeast(0L) }, enabled = loaded.start != 0L) {
                    GlyphIcon(Glyphs.Previous, stringResource(R.string.chat_find_previous))
                }
                Text("${loaded.start}–${loaded.end} / ${loaded.size} B", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                IconButton(onClick = { offset = loaded.end }, enabled = loaded.end < loaded.size) {
                    GlyphIcon(Glyphs.Next, stringResource(R.string.chat_find_next))
                }
            }
            SearchableText(loaded.text, query, { query = it }, "vault_text", scene = ReadingScene.PREVIEW)
        }
        unavailable && entry.name.substringAfterLast('.').lowercase() in setOf("png", "jpg", "jpeg", "webp", "gif", "avif", "heic", "bmp") ->
            VaultImage(vault, entry, version)
        unavailable -> HubRow(Glyphs.Manage, stringResource(R.string.file_manager_open_with),
            stringResource(R.string.vault_binary), onClick = external)
        else -> LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}

@Composable
private fun VaultImage(vault: WorkVault, entry: VaultEntry, version: VaultVersion) {
    val context = LocalContext.current
    var file by remember(version.id) { mutableStateOf<File?>(null) }
    var error by remember(version.id) { mutableStateOf(false) }
    var zoom by remember { mutableStateOf(false) }
    LaunchedEffect(version.id) {
        withContext(Dispatchers.IO) {
            val output = File.createTempFile("vault-image-", "." + entry.name.substringAfterLast('.'), context.cacheDir)
            try {
                output.outputStream().use { vault.exportFile(entry.id, version.id, it) }
                file = output
                kotlinx.coroutines.awaitCancellation()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = true
            } finally {
                output.delete()
            }
        }
    }
    if (error) Text(stringResource(R.string.work_error))
    file?.let { data ->
        AsyncImage(data, entry.name, Modifier.fillMaxSize().clickable { zoom = true })
        if (zoom) ImagePreviewDialog(images = listOf(data.toUri().toString()), onDismissRequest = { zoom = false })
    }
}

@Composable
private fun VaultTrash(vault: WorkVault, state: VaultState, run: VaultAction) {
    var purging by remember { mutableStateOf<List<VaultEntry>>(emptyList()) }
    val trash = state.entries.filter { it.trashed }
    Text(stringResource(R.string.vault_trash), Modifier.padding(vertical = 12.dp), style = MaterialTheme.typography.titleMedium)
    LazyColumn {
        if (trash.isEmpty()) item { Text(stringResource(R.string.work_empty)) }
        items(trash, key = { it.id }) { e ->
            Text(state.path(e.id), style = MaterialTheme.typography.bodyMedium)
            Row {
                TextButton(onClick = { run { vault.trash(e.id, false) } }) { Text(stringResource(R.string.vault_restore)) }
                TextButton(onClick = { purging = listOf(e) + state.tree(e.id).filterNot { it.id == e.id } }) {
                    Text(stringResource(R.string.vault_purge), color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
    if (purging.isNotEmpty()) VaultDialog(R.string.vault_purge, { purging = emptyList() }, confirm = {
        val id = purging.first().id
        val outstanding = purging
        run {
            vault.purge(id, outstanding)
            purging = emptyList()
        }
    }) {
        purging.forEach { entry ->
            Text(entry.name + " · " + entry.versions.size + " " + stringResource(R.string.vault_versions))
            entry.versions.forEachIndexed { i, v ->
                Text("v${i + 1} " + v.label + " " + v.references.joinToString(), style = MaterialTheme.typography.bodySmall)
            }
            entry.links.forEach { Text(it.path) }
        }
        Text(stringResource(R.string.file_manager_delete_desc), color = MaterialTheme.colorScheme.error)
    }
}
