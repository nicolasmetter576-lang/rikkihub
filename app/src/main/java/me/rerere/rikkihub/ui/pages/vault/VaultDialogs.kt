package me.rerere.rikkihub.ui.pages.vault

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.saveable.rememberSaveable
import me.rerere.rikkihub.ui.pages.work.LocalWorkLeaveGuard
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.ui.context.LocalNavController
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import me.rerere.rikkihub.data.vault.*
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.pages.work.HubRow
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.utils.fileSizeToString
import me.rerere.rikkihub.utils.toLocalDateTime
import me.rerere.workspace.WorkspaceFileEntry
import java.time.Instant

private val VaultMode.label get() = when (this) {
    VaultMode.COPY -> R.string.vault_local
    VaultMode.ORIGINAL -> R.string.vault_original
    VaultMode.TWO_WAY -> R.string.vault_two_way
    VaultMode.ONCE -> R.string.vault_once
    VaultMode.PUBLISH -> R.string.vault_publish
}

private fun Set<String>.toggle(id: String) = if (id in this) this - id else this + id

@Composable
internal fun WorkspacePicker(
    vault: WorkVault, parent: String?, selected: List<VaultEntry>, versionId: String?, project: String?, task: String?,
    close: () -> Unit, device: (() -> Unit)? = null, source: String? = null, sources: Set<String> = emptySet(),
) {
    val workspaces by remember(vault) { vault.workspaces.listFlow() }.collectAsStateWithLifecycle(initialValue = emptyList())
    val importing = selected.isEmpty()
    var workspace by remember { mutableStateOf(source) }
    var destinationFolder by remember { mutableStateOf(parent) }
    var browseVault by remember { mutableStateOf(false) }
    var directory by remember(workspace) { mutableStateOf("") }
    var picked by remember(workspace) { mutableStateOf(sources) }
    var listing by remember(workspace, directory) { mutableStateOf<List<WorkspaceFileEntry>?>(null) }
    var failed by remember(workspace, directory) { mutableStateOf(false) }
    var mode by remember { mutableStateOf(if (importing) VaultMode.COPY else VaultMode.ONCE) }
    var name by remember { mutableStateOf(selected.singleOrNull()?.name.orEmpty()) }
    var include by remember { mutableStateOf("") }
    var exclude by remember { mutableStateOf("") }
    var extensions by remember { mutableStateOf("") }
    var moving by remember { mutableStateOf(false) }
    var includeFuture by remember(workspace) { mutableStateOf(false) }
    val affectsNew = !importing && mode != VaultMode.ONCE && selected.any { vault.current.containsChatFolder(it.id) }
    var filters by remember { mutableStateOf(false) }
    val id = workspace
    val title = if (importing) R.string.vault_collect else R.string.vault_project
    val destination = listOf(directory, name.trim()).filter { it.isNotBlank() }.joinToString("/")
    val ready = id != null && if (importing) picked.isNotEmpty() else listing != null &&
        (selected.size > 1 || name.isNotBlank())
    val label = stringResource(title)
    val canMove = when (mode) {
        VaultMode.COPY -> sources.isEmpty() && listing?.filter { it.path in picked }?.none { it.isDirectory } == true
        VaultMode.ONCE -> versionId == null
        else -> false
    }
    LaunchedEffect(id, directory) {
        if (id != null && source == null) {
            try {
                listing = withContext(Dispatchers.IO) { vault.transfer.listing(id, directory) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
            }
        }
    }
    VaultForm(title, close, dialog = source != null, enabled = ready, confirm = {
        if (ready) {
            val paths = picked
            val move = canMove && moving
            val snapshot = vault.current
            val movingTrees = if (move && !importing) selected.associate { entry ->
                entry.id to snapshot.tree(entry.id)
            } else emptyMap()
            vault.transfer.submit(label) {
                if (importing) {
                    paths.forEach { vault.transfer.collect(id, it, destinationFolder, mode, include, exclude, extensions, project, task, move) }
                } else {
                    selected.forEach { e ->
                        val path = if (selected.size == 1) destination else listOf(directory, e.name).filter { it.isNotEmpty() }.joinToString("/")
                        val explicit = if (mode == VaultMode.ONCE && !e.folder) versionId ?: e.version().id else null
                        vault.transfer.project(e.id, checkNotNull(id), path, mode, explicit, movingTrees[e.id], includeFuture)
                    }
                }
            }
            close()
        } else if (id == null) close()
    }) {
        if (id == null) {
            if (device != null) HubRow(Glyphs.File, stringResource(R.string.file_manager_import_files), onClick = device)
            Text(stringResource(R.string.vault_workspace), color = MaterialTheme.colorScheme.primary)
            workspaces.forEach { w -> HubRow(Glyphs.Terminal, w.name) { workspace = w.id } }
            if (workspaces.isEmpty()) {
                val nav = LocalNavController.current
                HubRow(Glyphs.More, stringResource(R.string.workspace_page_create)) {
                    close()
                    nav.navigate(Screen.Workspaces)
                }
            }
        } else {
            val titleText = workspaces.find { it.id == id }?.name.orEmpty()
            if (source == null) {
                TextButton(onClick = {
                    if (directory.isNotEmpty()) directory = directory.substringBeforeLast('/', "")
                    else workspace = null
                    picked = emptySet()
                }) { Text("‹ $titleText / $directory") }
            } else Text(titleText + " · " + sources.joinToString())
            val modes = if (importing) listOf(VaultMode.COPY, VaultMode.ORIGINAL, VaultMode.TWO_WAY)
                else if (versionId != null) listOf(VaultMode.ONCE)
                else listOf(VaultMode.ONCE, VaultMode.PUBLISH, VaultMode.TWO_WAY)
            modes.forEach { value -> VaultChoice(stringResource(value.label), mode == value) { mode = value } }
            if (affectsNew) {
                Text(stringResource(R.string.vault_future_hint))
                VaultCheck(stringResource(R.string.vault_future), includeFuture) { includeFuture = it }
            }
            if (canMove) VaultCheck(stringResource(R.string.workspace_move), moving) { moving = it }
            if (importing) {
                if (vault.current.entries.any { it.folder }) {
                    TextButton(onClick = { browseVault = !browseVault }) {
                        Text(stringResource(R.string.work_documents) + " / " + destinationFolder?.let(vault.current::path).orEmpty())
                    }
                    if (browseVault) {
                        VaultChoice(stringResource(R.string.work_documents), destinationFolder == null) {
                            destinationFolder = null; browseVault = false
                        }
                        vault.current.entries.filter { it.folder && vault.current.visible(it) }.forEach { e ->
                            VaultChoice(vault.current.path(e.id), destinationFolder == e.id) {
                                destinationFolder = e.id; browseVault = false
                            }
                        }
                    }
                }
                TextButton(onClick = { filters = !filters }) { Text(stringResource(R.string.hub_filter)) }
                if (filters) {
                    VaultField(R.string.vault_include, include) { include = it }
                    VaultField(R.string.vault_exclude, exclude) { exclude = it }
                    VaultField(R.string.vault_extensions, extensions) { extensions = it }
                }
            } else if (selected.size == 1) VaultField(R.string.vault_path, name) { name = it }
            if (source == null) {
                Text(stringResource(if (importing) R.string.vault_choose_file else R.string.vault_path),
                    color = MaterialTheme.colorScheme.primary)
                if (failed) Text(stringResource(R.string.vault_error))
                else if (listing == null) LinearProgressIndicator()
                listing?.forEach { item ->
                    if (item.isDirectory) Row {
                        if (importing) Checkbox(item.path in picked, { picked = picked.toggle(item.path) })
                        TextButton(onClick = { directory = item.path; picked = emptySet() }) { Text(item.name + " ›") }
                    } else if (importing) VaultCheck(item.name, item.path in picked) { picked = picked.toggle(item.path) }
                }
            }
        }
    }
}

@Composable
internal fun Association(vault: WorkVault, entries: List<VaultEntry>, run: VaultAction, close: () -> Unit) {
    val projectState by vault.projects.state.collectAsStateWithLifecycle()
    val initial = remember { entries }
    val sharedProjects = initial.map { it.projectIds }.reduce { a, b -> a intersect b }
    val sharedTasks = initial.map { it.taskIds }.reduce { a, b -> a intersect b }
    var projects by remember { mutableStateOf(sharedProjects) }
    var tasks by remember { mutableStateOf(sharedTasks) }
    VaultDialog(R.string.vault_projects, close, confirm = {
        run {
            initial.forEach { e ->
                vault.associate(e.id, (e.projectIds - sharedProjects) + projects, (e.taskIds - sharedTasks) + tasks)
            }
        }
    }) {
        Text(stringResource(R.string.vault_related_hint))
        projectState.projects.forEach { p ->
            VaultCheck(p.name, p.id in projects) { projects = projects.toggle(p.id) }
            projectState.tasks.filter { it.projectId == p.id }.forEach { t ->
                VaultCheck("    " + t.name, t.id in tasks) { tasks = tasks.toggle(t.id) }
            }
        }
        if (projectState.projects.isEmpty()) Text(stringResource(R.string.work_empty))
    }
}

@Composable
internal fun Permissions(vault: WorkVault, entry: VaultEntry, run: VaultAction, close: () -> Unit) {
    val projectState by vault.projects.state.collectAsStateWithLifecycle()
    val state by vault.state.collectAsStateWithLifecycle()
    var selected by remember { mutableStateOf<VaultGrant?>(null) }
    val grant = selected
    var includeFuture by remember(grant?.entryId, grant?.projectId, grant?.memberId) { mutableStateOf(false) }
    val labels = mapOf(
        VaultCapability.READ to R.string.vault_read, VaultCapability.ADD to R.string.vault_add,
        VaultCapability.MODIFY to R.string.edit, VaultCapability.PROJECT to R.string.vault_project,
        VaultCapability.DELETE to R.string.common_delete,
    )
    fun policyLabel(policy: VaultPolicy) = when (policy) {
        VaultPolicy.ALLOW -> R.string.vault_allow
        VaultPolicy.ASK -> R.string.vault_ask
        VaultPolicy.DENY -> R.string.vault_deny
        VaultPolicy.FIRST -> R.string.vault_first
    }
    VaultForm(R.string.vault_permissions, close, confirm = if (grant == null) null else {
        { run { vault.grant(grant.copy(approved = emptySet()), includeFuture = includeFuture); close() } }
    }) {
        Text(stringResource(R.string.vault_permission_hint))
        if (grant != null) {
            Text(projectState.projects.find { it.id == grant.projectId }?.name
                ?: projectState.members.find { it.id == grant.memberId }?.signature.orEmpty())
            VaultCapability.entries.filter { it != VaultCapability.ADD || entry.folder }.forEach { ability ->
                var popup by remember { mutableStateOf(false) }
                Box {
                    TextButton(onClick = { popup = true }) {
                        Text(stringResource(labels.getValue(ability)) + " · " +
                            stringResource(policyLabel(grant.policies[ability] ?: VaultPolicy.DENY)))
                    }
                    DropdownMenu(expanded = popup, onDismissRequest = { popup = false }) {
                        VaultPolicy.entries.forEach { value ->
                            DropdownMenuItem(text = { Text(stringResource(policyLabel(value))) }, onClick = {
                                selected = grant.copy(policies = grant.policies + (ability to value))
                                popup = false
                            })
                        }
                    }
                }
            }
            if (state.containsChatFolder(entry.id) && grant.policies.values.any { it != VaultPolicy.DENY }) {
                Text(stringResource(R.string.vault_future_hint))
                VaultCheck(stringResource(R.string.vault_future), includeFuture) { includeFuture = it }
            }
            TextButton(onClick = { run { vault.grant(grant, remove = true); close() } }) { Text(stringResource(R.string.common_delete)) }
        } else {
            val existing = state.grants.filter { it.entryId == entry.id }
            projectState.projects.forEach { p ->
                val rule = existing.firstOrNull { it.projectId == p.id && it.conversationId == null }
                HubRow(Glyphs.Work, p.name, if (rule == null) "" else stringResource(R.string.vault_permissions)) {
                    selected = rule ?: VaultGrant(null, p.id, entry.id, emptyMap())
                }
                projectState.tasks.filter { it.projectId == p.id }.forEach { t ->
                    projectState.team(t.id).forEach { member ->
                        val personal = existing.find { it.memberId == member.id }
                        HubRow(Glyphs.Prompt, t.name + " · " + member.signature,
                            if (personal != null) stringResource(R.string.vault_permissions) else "") {
                            selected = personal ?: VaultGrant(member.conversationId, null, entry.id, emptyMap(), memberId = member.id)
                        }
                    }
                }
            }
            if (projectState.projects.isEmpty()) Text(stringResource(R.string.work_empty))
        }
    }
}

@Composable
internal fun SpaceDialog(vault: WorkVault, run: VaultAction, close: () -> Unit) {
    val state = vault.current
    val space by produceState<VaultSpace?>(null, state) { value = vault.space() }
    var count by remember { mutableStateOf(state.keepVersions.toString()) }
    var days by remember { mutableStateOf(state.keepDays.toString()) }
    var history by remember { mutableStateOf(state.historyMb.toString()) }
    var cache by remember { mutableStateOf(state.cacheMb.toString()) }
    VaultDialog(R.string.vault_space, close, confirm = {
        run { vault.retention(count.toInt(), days.toInt(), history.toLong(), cache.toLong()) }
    }) {
        space?.let { sizes ->
            listOf(R.string.vault_space to sizes.used, R.string.vault_versions to sizes.history,
                R.string.vault_trash to sizes.trash, R.string.vault_offline to sizes.cached,
                R.string.vault_free to sizes.reclaimable).forEach { (key, size) ->
                Text(stringResource(key) + " · " + size.fileSizeToString())
            }
            if (sizes.reclaimable > 0) TextButton(onClick = { run { vault.clean() } }) { Text(stringResource(R.string.vault_clean)) }
        }
        Text(stringResource(R.string.vault_storage_hint))
        VaultField(R.string.vault_history_count, count) { count = it }
        VaultField(R.string.vault_days, days) { days = it }
        Text("MiB")
        VaultField(R.string.vault_versions, history) { history = it }
        VaultField(R.string.vault_offline, cache) { cache = it }
    }
}

@Composable
internal fun BackupDialog(
    vault: WorkVault, parent: String?, projectId: String?, run: VaultAction, close: () -> Unit, open: (Screen.Work) -> Unit,
) {
    var receipt by remember { mutableStateOf<VaultRestore?>(null) }
    var exported by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val projects by vault.projects.state.collectAsStateWithLifecycle()
    var history by remember { mutableStateOf(true) }
    var links by remember { mutableStateOf(true) }
    var project by remember { mutableStateOf(projectId) }
    var cloud by remember { mutableStateOf<VaultCloud?>(null) }
    // 文件名连同读取它的来源，切换来源后晚到的旧列表不能混进来
    var found by remember { mutableStateOf<Pair<VaultCloud, List<String>>?>(null) }
    var listing by remember { mutableStateOf<Job?>(null) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) run {
            withContext(Dispatchers.IO) {
                checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { vault.backup(it, parent, project, history, links) }
            }
            exported = true
        }
    }
    val restore = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) run {
            receipt = withContext(Dispatchers.IO) {
                checkNotNull(context.contentResolver.openInputStream(uri)).use { vault.importBackup(it) }
            }
        }
    }
    VaultForm(R.string.vault_backup, close) {
        receipt?.let { result ->
            Text(stringResource(if (result.added.isEmpty() && result.history.isEmpty()) R.string.vault_no_restore
                else R.string.vault_restored, result.added.size, result.history.size, result.review))
            result.skipped.forEach { (reason, paths) ->
                val label = when (reason) {
                    VaultRestore.Skip.DELETED -> R.string.vault_skip_deleted
                    VaultRestore.Skip.IDENTITY -> R.string.vault_skip_identity
                    VaultRestore.Skip.SHARED -> R.string.vault_skip_shared
                    VaultRestore.Skip.PARENT -> R.string.vault_skip_parent
                }
                Text(stringResource(label, paths.joinToString()), color = MaterialTheme.colorScheme.error)
            }
            result.history.forEach { (file, id) ->
                if (vault.current.entries.none { it.id == file }) return@forEach
                HubRow(Glyphs.Document, vault.current.path(file), stringResource(R.string.vault_compare)) {
                    open(Screen.Work("vault", target = "version", id = file, extra = id))
                }
            }
            result.added.forEach { file ->
                val item = vault.current.entries.find { it.id == file } ?: return@forEach
                HubRow(if (item.folder) Glyphs.File else Glyphs.Document, vault.current.path(file)) {
                    open(if (vault.current.visible(item)) Screen.Work("vault", target = "entry", id = file)
                        else Screen.Work("vault", target = "trash"))
                }
            }
            HorizontalDivider()
        }
        if (exported) Text(stringResource(R.string.work_saved))
        Text(stringResource(R.string.vault_restore_hint))
        Text(stringResource(R.string.vault_backup_hint))
        if (parent == null) {
            VaultChoice(stringResource(R.string.hub_all), project == null) { project = null }
            projects.projects.forEach { VaultChoice(it.name, project == it.id) { project = it.id } }
        } else Text(vault.current.path(parent))
        VaultCheck(stringResource(R.string.vault_versions), history) { history = it }
        VaultCheck(stringResource(R.string.vault_links), links) { links = it }
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            listOf(null, VaultCloud.WEBDAV, VaultCloud.S3).forEach { c ->
                TextButton(onClick = { listing?.cancel(); cloud = c; found = null; failed = false }) {
                    Text(when (c) { null -> stringResource(R.string.vault_device); VaultCloud.WEBDAV -> "WebDAV"; VaultCloud.S3 -> "S3" },
                        color = if (c == cloud) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Row {
            TextButton(onClick = {
                val target = cloud
                exported = false
                receipt = null
                if (target == null) save.launch("vault.zip") else run {
                    vault.cloud(target, null, true, parent, project, history, links)
                    exported = true
                }
            }) { Text(stringResource(R.string.common_export)) }
            TextButton(onClick = {
                val target = cloud
                exported = false
                receipt = null
                if (target == null) restore.launch(arrayOf("application/zip")) else {
                    listing?.cancel()
                    failed = false
                    listing = scope.launch {
                        try {
                            found = target to vault.cloud(target, null, false, null, null, history, links)
                        } catch (_: Exception) {
                            ensureActive() // 被取消的旧请求可能抛 IOException
                            failed = true
                        }
                    }
                }
            }) { Text(stringResource(R.string.vault_restore)) }
        }
        if (failed) Text(stringResource(R.string.vault_error))
        found?.let { (source, names) ->
            names.forEach { name ->
                TextButton(onClick = { run { vault.cloud(source, name, false, null, null, history, links) { receipt = it } } }) { Text(name) }
            }
        }
    }
}

@Composable
private fun VaultForm(
    title: Int,
    close: () -> Unit,
    dialog: Boolean = false,
    enabled: Boolean = true,
    confirm: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val label = if (title == R.string.vault_permissions) R.string.common_save else title
    if (dialog) {
        VaultDialog(title, close, confirm = confirm, confirmText = stringResource(label), body = content)
        return
    }
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(6.dp), content = content)
        if (confirm != null) TextButton(onClick = confirm, enabled = enabled, modifier = Modifier.align(Alignment.End)) {
            Text(stringResource(label))
        }
    }
}

@Composable
private fun VaultVersion.sourceLabel(): String = when (source.substringBefore('/')) {
    "document", "conversation" -> stringResource(R.string.vault_legacy)
    "workspace" -> stringResource(R.string.vault_workspace) + " · " + source.substringAfter('/').substringAfter('/')
    "restore" -> stringResource(R.string.vault_restore)
    "merge" -> stringResource(R.string.vault_merge)
    "device" -> stringResource(R.string.vault_device)
    "user" -> stringResource(R.string.work_user)
    else -> source
}

@Composable
internal fun Versions(entry: VaultEntry, open: (Screen.Work) -> Unit) {
    LazyColumn(Modifier.fillMaxSize()) {
        items(entry.versions.asReversed(), key = { it.id }) { v ->
            HubRow(Glyphs.Document, listOfNotNull(
                v.versionLabel(), v.label.ifBlank { null },
                if (v.id == entry.version().id) stringResource(R.string.board_history_current) else null,
            ).joinToString(" · "),
                listOfNotNull(
                    Instant.ofEpochMilli(v.createdAt).toLocalDateTime().toString(), v.sourceLabel(), v.size.fileSizeToString(),
                    if (v.protected) stringResource(R.string.vault_protected) else null,
                ).joinToString(" · "),
            ) { open(Screen.Work("vault", target = "version", id = entry.id, extra = v.id)) }
        }
    }
}

@Composable
internal fun VersionDetails(
    vault: WorkVault, entry: VaultEntry, version: VaultVersion, run: VaultAction, open: (Screen.Work) -> Unit, send: (() -> Unit)?,
) {
    var name by rememberSaveable(version.id) { mutableStateOf(version.label) }
    var locked by rememberSaveable(version.id) { mutableStateOf(version.locked) }
    val latest = entry.version()
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(version.sourceLabel() + " · " + Instant.ofEpochMilli(version.createdAt).toLocalDateTime(), style = MaterialTheme.typography.bodySmall)
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            TextButton(onClick = { open(Screen.Work("vault", target = "entry", id = entry.id, extra = version.id)) }) {
                Text(stringResource(R.string.book_branch_open))
            }
            if (send != null) TextButton(onClick = send) { Text(stringResource(R.string.work_transfer)) }
        }
        if (version.id != latest.id) {
            Text(version.versionLabel() + " → " + stringResource(R.string.vault_current_version, latest.versionLabel()))
            Comparison(vault, version, latest)
            TextButton(onClick = { run {
                vault.restore(entry.id, version.id, latest.id)
                open(Screen.Work("vault", target = "entry", id = entry.id))
            } }) {
                Text(stringResource(if (version.backup) R.string.vault_backup_current else R.string.vault_restore_version))
            }
        }
        if (version.references.isNotEmpty()) Text(stringResource(R.string.vault_references) + " · " + version.references.size)
        VaultField(R.string.workspace_page_name, name) { name = it }
        VaultCheck(stringResource(R.string.vault_locked), locked) { locked = it }
        TextButton(enabled = version.label != name.trim() || version.locked != locked, onClick = { run {
            vault.editVersion(entry.id, version.id) { it.copy(label = name.trim(), locked = locked) }
        } }) { Text(stringResource(R.string.common_save)) }
    }
}

@Composable
private fun Comparison(vault: WorkVault, old: VaultVersion, next: VaultVersion) {
    var diff by remember(old.id, next.id) { mutableStateOf<VaultTextDiff?>(null) }
    var unavailable by remember(old.id, next.id) { mutableStateOf(false) }
    LaunchedEffect(old.id, next.id) {
        try {
            val before = vault.slice(old)
            val after = vault.slice(next)
            require(!before.truncated && !after.truncated)
            diff = withContext(Dispatchers.Default) { VaultTextDiff.of(before.text, after.text) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) { unavailable = true }
    }
    if (unavailable) Text("SHA-256\n${old.hash}\n${next.hash}", style = MaterialTheme.typography.bodySmall)
    diff?.let { result ->
        val changes = result.blocks.filterIsInstance<VaultTextDiff.Block.Changed>()
        if (changes.isEmpty()) Text(stringResource(R.string.book_history_same))
        changes.forEach { block -> DiffLines(block.old, block.new, block.spans) }
    }
}

@Composable
internal fun VaultConnections(
    vault: WorkVault, entry: VaultEntry, selected: String?, run: VaultAction, open: (Screen.Work) -> Unit,
) {
    val workspaces by remember(vault) { vault.workspaces.listFlow() }.collectAsStateWithLifecycle(initialValue = emptyList())
    val link = entry.links.find { it.id == selected }
    val attention = entry.attentionLinks
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (link == null) {
            if (entry.links.isEmpty()) Text(stringResource(R.string.work_empty))
            val links = if (selected == "attention") attention else entry.links.sortedByDescending { it in attention }
            links.forEach { item ->
                val name = workspaces.find { it.id == item.workspaceId }?.name ?: stringResource(R.string.vault_missing)
                HubRow(Glyphs.Terminal, "$name · ${item.path}", stringResource(item.mode.label) + " · " + statusLabel(item)) {
                    val page = if (item.status == LinkStatus.CONFLICT && item.incoming != null) "conflict" else "connections"
                    open(Screen.Work("vault", target = page, id = entry.id, extra = item.id))
                }
            }
            if (links.isNotEmpty()) TextButton(onClick = { run { vault.transfer.refresh(entry.id) } }) {
                Text(stringResource(R.string.vault_sync))
            }
        } else {
            Text(workspaces.find { it.id == link.workspaceId }?.name.orEmpty() + " / " + link.path)
            Text(statusLabel(link), color = MaterialTheme.colorScheme.primary)
            if (link.status == LinkStatus.REVIEW) {
                Text(stringResource(R.string.vault_verify))
                TextButton(onClick = { run {
                    vault.transfer.configure(entry, link, false)
                    vault.transfer.enqueue(entry.id)
                } }) { Text(stringResource(R.string.vault_review)) }
            } else if (link.incoming != null) {
                TextButton(onClick = { open(Screen.Work("vault", target = "conflict", id = entry.id, extra = link.id)) }) {
                    Text(stringResource(R.string.vault_compare))
                }
            } else if (!entry.folder && link.continuous) {
                if (link in attention) {
                    Text(stringResource(R.string.vault_write_back))
                    TextButton(onClick = { open(Screen.Work("vault", target = "place", id = entry.id)) }) {
                        Text(stringResource(R.string.vault_project))
                    }
                }
                VaultCheck(stringResource(R.string.vault_propagate), link.propagateDelete) {
                    run { vault.transfer.configure(entry, link, it); vault.transfer.enqueue(entry.id) }
                }
            }
            TextButton(onClick = { run { vault.transfer.unlink(entry.id, link.id) } }) { Text(stringResource(R.string.vault_unlink)) }
        }
    }
}

@Composable
internal fun VaultConflict(vault: WorkVault, entry: VaultEntry, id: String?, open: (Screen.Work) -> Unit) {
    val workspaces by remember(vault) { vault.workspaces.listFlow() }.collectAsStateWithLifecycle(initialValue = emptyList())
    val link = entry.links.find { it.id == id }
    val other = link?.incoming
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var receipt by rememberSaveable { mutableStateOf<String?>(null) }
    var resultId by rememberSaveable { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf(false) }
    var choice by rememberSaveable { mutableStateOf<Resolution?>(null) }
    var edited by rememberSaveable { mutableStateOf<String?>(null) }
    if (other == null || link.status != LinkStatus.CONFLICT) {
        Text(receipt ?: stringResource(if (saving) R.string.vault_pending else R.string.work_conflict))
        resultId?.let { result ->
            TextButton(onClick = { open(Screen.Work("vault", target = "entry", id = result)) }) {
                Text(stringResource(R.string.book_branch_open))
            }
        }
        return
    }
    val local = entry.version(link.versionId)
    val destination = workspaces.find { it.id == link.workspaceId }?.name ?: stringResource(R.string.vault_workspace)
    var content by remember(local.id, other.id) { mutableStateOf<Pair<VaultSlice, VaultSlice>?>(null) }
    var proposed by remember(local.id, other.id) { mutableStateOf<String?>(null) }
    var unavailable by remember(local.id, other.id) { mutableStateOf(false) }
    LaunchedEffect(local.id, other.id) {
        try {
            val left = vault.slice(local)
            val right = vault.slice(other)
            content = left to right
            if (!left.truncated && !right.truncated) {
                proposed = left.text
                val ancestor = entry.versions.findLast { it.hash == link.base }
                if (ancestor != null) {
                    val initial = vault.slice(ancestor)
                    if (!initial.truncated) withContext(Dispatchers.Default) {
                        val analysis = VaultTextMerge.analyze(initial.text, left.text, right.text)
                        if (!analysis.wholeOnly && analysis.blocks.all { it.defaultChoice != null }) {
                            val choices = analysis.blocks.associate { it.index to checkNotNull(it.defaultChoice) }
                            VaultTextMerge.apply(initial.text, left.text, right.text, choices).text
                        } else null
                    }?.let { proposed = it }
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { unavailable = true }
    }
    val guard = LocalWorkLeaveGuard.current
    var discard by remember { mutableStateOf<(() -> Unit)?>(null) }
    if (edited != null || saving) {
        DisposableEffect(guard, saving) {
            val protect: (() -> Unit) -> Unit = { proceed -> if (!saving) discard = proceed }
            guard.beforeLeave = protect
            onDispose { if (guard.beforeLeave === protect) guard.beforeLeave = null }
        }
    }
    discard?.let { proceed ->
        VaultDialog(R.string.work_unsaved, { discard = null }, confirm = { edited = null; discard = null; proceed() }) {
            Text(entry.name)
        }
    }
    var basis by rememberSaveable { mutableStateOf(entry.version().id + other.id) }
    val changed = basis != entry.version().id + other.id
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(R.string.vault_conflict_hint))
        Text(stringResource(R.string.work_documents) + " · " + local.versionLabel(), style = MaterialTheme.typography.titleSmall)
        Text(vault.current.path(entry.id) + " · " + Instant.ofEpochMilli(local.createdAt).toLocalDateTime(), style = MaterialTheme.typography.bodySmall)
        content?.first?.let { Text(it.text, maxLines = 5, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) }
        Text(destination + " · " + link.path, style = MaterialTheme.typography.titleSmall)
        Text(Instant.ofEpochMilli(other.createdAt).toLocalDateTime().toString(), style = MaterialTheme.typography.bodySmall)
        content?.second?.let { Text(it.text, maxLines = 5, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) }
        if (content != null || unavailable) Comparison(vault, local, other)
        if (failure || changed) Text(stringResource(R.string.vault_resolve_error), color = MaterialTheme.colorScheme.error)
        Resolution.entries.filter { it != Resolution.MERGE || proposed != null }.forEach { value ->
            val label = when (value) {
                Resolution.LIBRARY -> R.string.vault_use_local
                Resolution.WORKSPACE -> R.string.vault_use_remote
                Resolution.BOTH -> R.string.vault_keep_both
                Resolution.MERGE -> R.string.vault_merge
            }
            VaultChoice(stringResource(label), choice == value && !changed) {
                choice = value
                basis = entry.version().id + other.id
                failure = false
            }
        }
        val selected = choice
        if (selected == Resolution.MERGE && (edited ?: proposed) != null) {
            VaultField(R.string.vault_merge, edited ?: proposed.orEmpty(), lines = 6) { edited = it }
        }
        if (selected != null && !changed) {
            val label = when (selected) {
                Resolution.LIBRARY -> R.string.vault_apply_local
                Resolution.WORKSPACE -> R.string.vault_apply_remote
                Resolution.BOTH -> R.string.vault_apply_both
                Resolution.MERGE -> R.string.vault_apply_merge
            }
            TextButton(enabled = !saving && (selected != Resolution.MERGE || proposed != null), onClick = {
                saving = true
                val text = if (selected == Resolution.MERGE) edited ?: proposed else null
                scope.launch {
                    try {
                        val result = vault.transfer.resolve(entry, link, selected, text)
                        resultId = result.id
                        receipt = context.getString(when (selected) {
                            Resolution.LIBRARY -> R.string.vault_applied_local
                            Resolution.WORKSPACE -> R.string.vault_applied_remote
                            Resolution.BOTH -> R.string.vault_applied_both
                            Resolution.MERGE -> R.string.vault_applied_merge
                        }, if (selected == Resolution.BOTH) vault.current.path(result.id)
                            else if (selected == Resolution.LIBRARY) link.path else result.version().number.toString())
                        edited = null
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { failure = true }
                    finally { saving = false }
                }
            }) { Text(stringResource(label, destination)) }
        }
    }
}

@Composable
private fun DiffLines(
    old: List<String>,
    new: List<String>,
    spans: List<List<VaultTextDiff.Span>>?,
    rejected: Boolean = false,
    showOld: Boolean = true,
) {
    val removedColor = MaterialTheme.colorScheme.error.copy(alpha = 0.18f)
    val addedColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)
    val muted = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurfaceVariant)
    val normal = MaterialTheme.typography.bodyMedium
    val oldStyle = if (rejected) normal else muted
    val newStyle = if (rejected) muted.copy(textDecoration = TextDecoration.LineThrough) else normal
    if (spans != null) {
        if (showOld) spans.forEach { line -> Text(paragraph(line, keep = VaultTextDiff.Kind.REMOVED, removedColor, strike = !rejected), style = oldStyle) }
        spans.forEach { line -> Text(paragraph(line, keep = VaultTextDiff.Kind.ADDED, addedColor), style = newStyle) }
    } else {
        if (showOld) {
            old.filter { it.isNotBlank() }.forEach { line ->
                Text(line, style = oldStyle, textDecoration = if (rejected) null else TextDecoration.LineThrough, modifier = Modifier.fillMaxWidth().background(removedColor))
            }
        }
        new.filter { it.isNotBlank() }.forEach { line ->
            Text(line, style = newStyle, modifier = Modifier.fillMaxWidth().background(addedColor))
        }
    }
}

/** 一段的一边：没变的字照印，[keep] 那种改动加底色（删掉的再划线），另一种不印。 */
private fun paragraph(spans: List<VaultTextDiff.Span>, keep: VaultTextDiff.Kind, color: Color, strike: Boolean = true): AnnotatedString = buildAnnotatedString {
    for (span in spans) {
        when (span.kind) {
            VaultTextDiff.Kind.SAME -> append(span.text)
            keep -> withStyle(
                SpanStyle(background = color, textDecoration = if (keep == VaultTextDiff.Kind.REMOVED && strike) TextDecoration.LineThrough else null),
            ) { append(span.text) }
            else -> Unit
        }
    }
}
