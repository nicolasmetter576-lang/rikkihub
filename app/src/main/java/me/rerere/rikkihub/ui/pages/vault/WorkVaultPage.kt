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
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalTablet
import me.rerere.rikkihub.ui.context.MaterialPage
import me.rerere.rikkihub.ui.pages.chat.TransferDocument
import me.rerere.rikkihub.ui.pages.chat.WorkDocument
import me.rerere.rikkihub.ui.pages.work.WorkHeading
import me.rerere.rikkihub.ui.pages.work.WorkOrganize
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.data.repository.ConversationRepository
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
    if (failure && route.target !in setOf("ledger", "documents", "local", "private")) {
        Text(stringResource(R.string.work_error), Modifier.padding(12.dp))
        return
    }
    val progress by vault.transfer.progress.collectAsStateWithLifecycle()
    val work = koinInject<ChatService>().work ?: return
    val nav = LocalNavController.current
    val tablet = LocalTablet.current
    val owner = tablet?.takeIf { it.enabled }?.workChat
    val entry = state.entries.find { it.id == route.id && route.target in setOf(
        "entry", "connections", "conflict", "version", "versions", "transfer", "permissions", "place", "backup", "import"
    ) }
    val projects by vault.projects.state.collectAsStateWithLifecycle()
    val folder = entry?.folder == true
    val version = entry?.takeUnless { it.folder }?.let { e ->
        if (route.extra == null) e.version() else e.versions.firstOrNull { it.id == route.extra }
    }
    val files = route.target in setOf("local", "documents", "private")
    var all by rememberSaveable(route) { mutableStateOf(route.target == "documents" || route.conversationId == null) }
    val conversation = route.conversationId?.takeIf { files && !all }
    val repository = koinInject<ConversationRepository>()
    val chatTitle by produceState<String?>(null, conversation) {
        value = conversation?.let { repository.getActiveConversationSummaries(listOf(it))[it]?.title }
    }
    val canSend by produceState(false, version) { value = version != null && vault.canSend(version) }
    val source by produceState<String?>(null, version) {
        value = version?.let { v ->
            v.workId?.let { work.ledger.version(it) }
                ?.takeIf { it.kind == "DOCUMENT" && it.sha256 == v.hash && it.bytes == v.size }?.id
        }
    }
    val listing = route.target in setOf(null, "project", "task") || route.target == "entry" && folder
    val project = when (route.target) {
        "project" -> route.id
        "import", "backup" -> route.extra
        else -> null
    }
    val task = when (route.target) {
        "task" -> route.id
        "import" -> route.query.ifBlank { null }
        else -> null
    }
    val trash = route.target == "trash"
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    var dialog by rememberSaveable(route) { mutableStateOf<Int?>(null) }
    var busy by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var selection by rememberSaveable(route) { mutableStateOf<Set<String>?>(null) }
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
            toaster.show(context.getString(R.string.vault_added), ToastType.Success)
            if (route.target == "import") onBack()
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

    if (route.target in setOf("entry", "connections", "conflict", "version", "versions", "permissions", "transfer", "place") &&
        (entry == null || !state.visible(entry))) {
        TextButton(onClick = onBack) { Text(stringResource(R.string.work_empty)) }
        return
    }

    @Composable fun action(label: Int, click: () -> Unit = { dialog = label }) {
        DropdownMenuItem(text = { Text(stringResource(label)) }, onClick = { menu = false; click() })
    }

    @Composable fun more(organize: (() -> Unit)? = null) {
        Box {
            IconButton(onClick = { menu = true }, modifier = Modifier.testTag("vault_more")) {
                GlyphIcon(Glyphs.Actions, stringResource(R.string.more_options))
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                if (entry != null) {
                    organize?.let { action(R.string.hub_organize, it) }
                    if (route.extra == null) {
                        action(R.string.vault_projects)
                        action(R.string.vault_links) { open(route.copy(target = "connections")) }
                        action(R.string.vault_permissions) { open(route.copy(target = "permissions")) }
                        action(R.string.workspace_device_files_move_rename)
                    }
                    if (!entry.folder) {
                        if (version != null && canSend && owner != null) {
                            action(R.string.vault_material) {
                                run {
                                    val snapshot = vault.snapshot(entry.id, version.id)
                                    nav.navigate(owner) {
                                        popUpTo(owner)
                                        launchSingleTop = true
                                    }
                                    tablet.open(MaterialPage.Document(snapshot.id, snapshot.conversationId, snapshot.sha256))
                                }
                            }
                        }
                        source?.let { workId ->
                            action(R.string.vault_legacy) {
                                open(Screen.Work("vault", route.conversationId, "ledger", workId))
                            }
                        }
                        action(R.string.common_export) { exporter.launch(entry.name) }
                        action(R.string.common_share) { run { share(vault, entry, route.extra, true) } }
                        action(R.string.file_manager_open_with) { run { share(vault, entry, route.extra, false) } }
                    }
                    if (route.extra == null) action(R.string.common_delete)
                }
                if (entry?.folder != false) {
                    action(R.string.vault_select) { selection = emptySet() }
                    action(R.string.vault_sync) {
                        vault.transfer.submit(context.getString(R.string.vault_sync)) { vault.transfer.refresh() }
                    }
                    action(R.string.vault_trash) { open(Screen.Work("vault", target = "trash")) }
                    action(R.string.vault_space)
                    action(R.string.vault_backup) { open(Screen.Work("vault", target = "backup", id = parent, extra = project)) }
                }
            }
        }
    }

    val title = when (route.target) {
        "connections" -> stringResource(R.string.vault_links)
        "conflict" -> stringResource(R.string.vault_conflict)
        "permissions" -> stringResource(R.string.vault_permissions)
        "versions" -> stringResource(R.string.vault_versions)
        "version" -> version?.versionLabel() ?: stringResource(R.string.vault_missing)
        "transfer" -> stringResource(R.string.work_transfer)
        "place" -> stringResource(R.string.vault_project)
        "import" -> stringResource(R.string.vault_collect)
        "backup" -> stringResource(R.string.vault_backup)
        "trash" -> stringResource(R.string.vault_trash)
        "private" -> stringResource(R.string.vault_chat_only)
        "ledger" -> stringResource(R.string.vault_legacy)
        "local", "documents" -> chatTitle?.takeIf { !all && it.isNotBlank() }?.let {
            stringResource(R.string.vault_files_local, it)
        } ?: stringResource(R.string.vault_legacy)
        else -> entry?.name ?: projects.projects.find { it.id == project }?.name ?:
            projects.tasks.find { it.id == task }?.name ?: stringResource(R.string.work_documents)
    }
    val subtitle = when {
        route.target == "entry" && entry != null -> listOfNotNull(entry.parentId?.let(state::path), version?.versionLabel())
            .joinToString(" · ").ifBlank { null }
        route.target == "transfer" -> listOfNotNull(entry?.name, version?.versionLabel()).joinToString(" · ")
        else -> entry?.name
    }
    WorkHeading(title, subtitle, onBack = if (selection != null) ({ selection = null }) else null) {
        if (selection != null) {
            TextButton(onClick = { selection = null }) { Text(stringResource(R.string.cancel)) }
        } else if (listing || route.target == "entry") {
            if (listing) Box {
                var create by remember { mutableStateOf(false) }
                IconButton(onClick = { create = true }, modifier = Modifier.testTag("vault_create")) {
                    GlyphIcon(Glyphs.AddReference, stringResource(R.string.file_manager_new))
                }
                DropdownMenu(expanded = create, onDismissRequest = { create = false }) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.file_manager_new)) }, onClick = {
                        create = false
                        dialog = R.string.file_manager_new
                    })
                    DropdownMenuItem(text = { Text(stringResource(R.string.vault_collect)) }, onClick = {
                        create = false
                        open(Screen.Work("vault", target = "import", id = parent, extra = project, query = task.orEmpty()))
                    })
                }
            }
            if (entry != null && route.target == "entry") WorkOrganize(route) { organize -> more(organize) }
            else more()
        }
    }
    fun send() {
        if (entry != null && version != null) open(route.copy(target = "transfer", extra = version.id, query = ""))
    }
    fun place(entries: List<VaultEntry>) {
        open(Screen.Work("vault", target = "place", id = entries.first().id, extra = route.extra,
            query = entries.drop(1).joinToString(",") { it.id }))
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
            files -> {
                if (route.conversationId != null) Row {
                    TextButton(enabled = all, onClick = { all = false }) { Text(stringResource(R.string.work_local)) }
                    TextButton(enabled = !all, onClick = { all = true }) { Text(stringResource(R.string.work_all)) }
                }
                val index = remember(state) { state.documentsByVersion() }
                VaultDocuments(work.ledger, conversation, privateOnly = route.target == "private") { document ->
                    val match = document.matchingFile(index)
                    if (match != null) show(match.first.id, match.second.id)
                    else open(Screen.Work("vault", conversation, "ledger", document.id))
                }
            }
            route.target == "ledger" -> WorkDocument(work, checkNotNull(route.id), route.conversationId.orEmpty(), onDismiss = onBack)
            route.target == "backup" -> BackupDialog(vault, parent, project, ::run, onBack, open)
            route.target == "import" -> WorkspacePicker(vault, parent, emptyList(), null, project, task, onBack,
                device = { importer.launch(arrayOf("*/*")) })
            route.target == "place" -> {
                val ids = route.query.split(',').filter(String::isNotEmpty) + checkNotNull(route.id)
                val items = state.entries.filter { it.id in ids && state.visible(it) }
                if (items.size == ids.size) WorkspacePicker(vault, null, items, route.extra, null, null, onBack)
                else Text(stringResource(R.string.vault_missing))
            }
            route.target == "permissions" && entry != null -> Permissions(vault, entry, ::run, onBack)
            route.target == "connections" && entry != null -> VaultConnections(vault, entry, route.extra, ::run, open)
            route.target == "conflict" && entry != null -> VaultConflict(vault, entry, route.extra, open)
            route.target == "versions" && entry != null -> Versions(entry, open)
            route.target == "version" && entry != null && version != null ->
                VersionDetails(vault, entry, version, ::run, open, if (canSend) ::send else null)
            route.target == "transfer" && entry != null && version != null -> TransferDocument(
                work, version.versionLabel(), resolve = { vault.snapshot(entry.id, version.id) }, file = entry,
                open = { nav.navigate(it) }, onDone = onBack,
            )
            trash -> VaultTrash(vault, state, ::run)
            entry != null && !entry.folder -> {
                if (version == null) TextButton(onClick = { show(entry.id) }) { Text(stringResource(R.string.vault_missing)) }
                else VaultDocument(vault, entry, version, route.extra != null, route.query, ::run,
                    onProject = { place(listOf(entry)) },
                    onLinks = {
                        val target = entry.attentionLinks.singleOrNull()
                        val page = if (target?.status == LinkStatus.CONFLICT && target.incoming != null) "conflict" else "connections"
                        open(Screen.Work("vault", target = page, id = entry.id, extra = target?.id))
                    },
                    onHistory = { open(Screen.Work("vault", target = "versions", id = entry.id)) },
                    external = { run { share(vault, entry, version.id, false) } },
                    onSend = if (canSend) ::send else null,
                    onCurrent = { show(entry.id) },
                )
            }
            else -> {
                val linked = remember(state, project, task, projects.tasks) {
                    if (project == null && task == null) emptyList() else {
                        val ids = projects.tasks.filter { it.projectId == project }.mapTo(hashSetOf()) { it.id }
                        state.entries.filter { e -> state.visible(e) && state.ancestors(e.id).any { a ->
                            project in a.projectIds || task in a.taskIds || a.taskIds.any { it in ids }
                        } }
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
                        TextButton(onClick = { place(selected) }) { Text(stringResource(R.string.vault_project)) }
                        TextButton(onClick = { dialog = R.string.vault_projects }) { Text(stringResource(R.string.vault_projects)) }
                        TextButton(onClick = { dialog = R.string.common_delete }) { Text(stringResource(R.string.common_delete)) }
                    }
                }
                if (parent != null) Row {
                    TextButton(onClick = { place(selected) }) { Text(stringResource(R.string.vault_project)) }
                    TextButton(onClick = { open(route.copy(target = "connections")) }) { Text(stringResource(R.string.vault_links)) }
                }
                LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                    if (parent == null && task == null && project == null && selection == null) item {
                        val docs by remember(work) { work.ledger.observeVersions() }
                            .collectAsStateWithLifecycle(emptyList())
                        val index = remember(state) { state.documentsByVersion() }
                        val count = remember(docs, index) { docs.count { it.matchingFile(index) == null } }
                        if (count > 0) HubRow(Glyphs.Notes, stringResource(R.string.vault_chat_only),
                            stringResource(R.string.vault_version_count, count)) {
                            open(Screen.Work("vault", target = "private"))
                        }
                    }
                    items(entries, key = { it.id }) { e ->
                        val version = e.versions.lastOrNull()
                        val subtitle = (e.attentionLinks.firstOrNull() ?: e.links.firstOrNull { it.pending })?.let {
                            if (it.status == LinkStatus.MISSING && it in e.attentionLinks) stringResource(R.string.hub_unwritten)
                            else statusLabel(it)
                        }
                            ?: version?.let { it.size.fileSizeToString() + " · " +
                                Instant.ofEpochMilli(e.modifiedAt).toLocalDateTime() }
                            ?: "${state.entries.count { it.parentId == e.id && !it.trashed }} " + stringResource(R.string.vault_files)
                        HubRow(if (e.folder) Glyphs.File else Glyphs.Document, e.name, subtitle,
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
                    // show() 会让本页带着对话框一起离开并存下状态，不清空的话返回后再新建会恢复这一份
                    name = ""
                    content = ""
                    folder = false
                    show(item.id)
                }
            }) {
                VaultCheck(stringResource(R.string.workspace_device_files_new_folder), folder) { folder = it }
                VaultField(R.string.workspace_page_name, name) { name = it }
                if (!folder) VaultField(R.string.vault_body, content, lines = 5) { content = it }
            }
        }
        R.string.vault_projects -> Association(vault, selected, ::run, ::close)
        R.string.vault_space -> SpaceDialog(vault, ::run, ::close)
        R.string.workspace_device_files_move_rename -> {
            val item = checkNotNull(entry)
            var name by remember { mutableStateOf(item.name) }
            var destination by remember { mutableStateOf(item.parentId) }
            val expanded = state.containsChatFolder(item.id) && !state.chatScope.containsAll(state.scopeAt(destination))
            var future by remember(destination) { mutableStateOf(false) }
            VaultDialog(modal, ::close, confirm = { run { vault.move(item.id, destination, name.trim(), expanded && future) } }) {
                if (expanded) {
                    Text(stringResource(R.string.vault_future_hint))
                    VaultCheck(stringResource(R.string.vault_future), future) { future = it }
                }
                VaultField(R.string.workspace_page_name, name) { name = it }
                VaultChoice(stringResource(R.string.work_documents), destination == null) { destination = null }
                state.entries.filter { it.folder && state.visible(it) && state.ancestors(it.id).none { e -> e.id == item.id } }.forEach {
                    VaultChoice(state.path(it.id), it.id == destination) { destination = it.id }
                }
            }
        }
        R.string.common_delete -> VaultDialog(modal, ::close, confirmText = stringResource(R.string.vault_delete_count, selected.size), confirm = {
            run {
                selected.forEach { vault.trash(it.id, true) }
                if (selection == null) onBack()
            }
        }) {
            Text(stringResource(R.string.vault_delete_hint))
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
    confirmText: String = stringResource(R.string.common_confirm),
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
            TextButton(onClick = confirm ?: close) { Text(if (confirm == null) stringResource(R.string.back) else confirmText) }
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
    onSend: (() -> Unit)?, onCurrent: () -> Unit,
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
                offset = match ?: 0L
            } else {
                page = withContext(Dispatchers.IO) {
                    vault.blocks.page(version, offset.coerceAtMost((version.size - 1).coerceAtLeast(0)) / PAGE_SIZE)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            unavailable = true
        }
    }
    val segment = offset.coerceIn(0, (version.size - 1).coerceAtLeast(0)) / PAGE_SIZE + 1
    val total = ((version.size - 1).coerceAtLeast(0) / PAGE_SIZE) + 1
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
        else Instant.ofEpochMilli(version.createdAt).toLocalDateTime().toString()
    Text(description + " · " + version.size.fileSizeToString(), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (editor != null) {
        if (total > 1) Text(stringResource(R.string.vault_edit_part, segment, total))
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
        TextButton(onClick = onHistory) { Text(stringResource(R.string.vault_versions)) }
        if (onSend != null) TextButton(onClick = onSend) { Text(stringResource(R.string.work_transfer)) }
        if (fixed) TextButton(onClick = onCurrent) { Text(stringResource(R.string.board_history_current)) }
        TextButton(onClick = onProject) { Text(stringResource(R.string.vault_project)) }
        if (!fixed) TextButton(onClick = onLinks) { Text(stringResource(R.string.vault_links) + " · " + entry.links.size) }
    }
    if (!fixed) (entry.attentionLinks.firstOrNull() ?: entry.links.firstOrNull { it.pending })?.let {
        val label = if (it.status == LinkStatus.MISSING && it in entry.attentionLinks) stringResource(R.string.hub_unwritten)
            else statusLabel(it)
        Text(label + " · " + it.path, Modifier.fillMaxWidth().clickable(onClick = onLinks).padding(vertical = 6.dp),
            color = if (it in entry.attentionLinks) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelLarge)
    }
    when {
        loaded != null -> {
            if (loaded.truncated) Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { offset = (segment - 2) * PAGE_SIZE }, enabled = segment > 1) {
                    GlyphIcon(Glyphs.Previous, stringResource(R.string.vault_prev_part))
                }
                Text(stringResource(R.string.vault_segment, segment, total), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                IconButton(onClick = { offset = segment * PAGE_SIZE }, enabled = segment < total) {
                    GlyphIcon(Glyphs.Next, stringResource(R.string.vault_next_part))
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
    if (purging.isNotEmpty()) VaultDialog(R.string.vault_purge, { purging = emptyList() }, confirmText = stringResource(R.string.vault_purge), confirm = {
        val id = purging.first().id
        val outstanding = purging
        run {
            vault.purge(id, outstanding)
            purging = emptyList()
        }
    }) {
        purging.forEach { entry ->
            Text(entry.name + " · " + entry.versions.size + " " + stringResource(R.string.vault_versions))
            entry.versions.forEach { v ->
                val references = if (v.references.isEmpty()) "" else " · " + stringResource(R.string.vault_references) + " " + v.references.size
                Text(v.versionLabel() + " " + v.label + references, style = MaterialTheme.typography.bodySmall)
            }
            entry.links.forEach { Text(it.path) }
        }
        Text(stringResource(R.string.file_manager_delete_desc), color = MaterialTheme.colorScheme.error)
    }
}
