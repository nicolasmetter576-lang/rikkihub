package me.rerere.rikkihub.ui.pages.vault

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.data.book.history.ChapterDiff
import me.rerere.rikkihub.data.book.history.BookBranchMerge
import me.rerere.rikkihub.ui.pages.extensions.workspace.book.DiffLines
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
    VaultDialog(title, close, confirm = {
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
                        vault.transfer.project(e.id, id, path, mode, explicit, movingTrees[e.id])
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
    VaultDialog(R.string.vault_permissions, close, confirm = if (grant == null) null else {
        { run { vault.grant(grant.copy(approved = emptySet())) } }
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
            TextButton(onClick = { run { vault.grant(grant, remove = true) } }) { Text(stringResource(R.string.common_delete)) }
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
internal fun BackupDialog(vault: WorkVault, parent: String?, projectId: String?, run: VaultAction, close: () -> Unit) {
    val context = LocalContext.current
    val projects by vault.projects.state.collectAsStateWithLifecycle()
    var history by remember { mutableStateOf(true) }
    var links by remember { mutableStateOf(true) }
    var project by remember { mutableStateOf(projectId) }
    var cloud by remember { mutableStateOf<VaultCloud?>(null) }
    var names by remember { mutableStateOf<List<String>?>(null) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) run {
            withContext(Dispatchers.IO) {
                checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { vault.backup(it, parent, project, history, links) }
            }
        }
    }
    val restore = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) run {
            withContext(Dispatchers.IO) {
                checkNotNull(context.contentResolver.openInputStream(uri)).use { vault.importBackup(it) }
            }
        }
    }
    VaultDialog(R.string.vault_backup, close) {
        Text(stringResource(R.string.vault_backup_hint))
        if (parent == null) {
            VaultChoice(stringResource(R.string.hub_all), project == null) { project = null }
            projects.projects.forEach { VaultChoice(it.name, project == it.id) { project = it.id } }
        } else Text(vault.current.path(parent))
        VaultCheck(stringResource(R.string.vault_versions), history) { history = it }
        VaultCheck(stringResource(R.string.vault_links), links) { links = it }
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            listOf(null, VaultCloud.WEBDAV, VaultCloud.S3).forEach { c ->
                TextButton(onClick = { cloud = c; names = null; failed = false }) {
                    Text(when (c) { null -> stringResource(R.string.vault_local); VaultCloud.WEBDAV -> "WebDAV"; VaultCloud.S3 -> "S3" },
                        color = if (c == cloud) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Row {
            TextButton(onClick = {
                val target = cloud
                if (target == null) save.launch("vault.zip") else run {
                    vault.cloud(target, null, true, parent, project, history, links)
                }
            }) { Text(stringResource(R.string.common_export)) }
            TextButton(onClick = {
                val target = cloud
                if (target == null) restore.launch(arrayOf("application/zip")) else scope.launch {
                    try {
                        names = vault.cloud(target, null, false, null, null, history, links)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) { failed = true }
                }
            }) { Text(stringResource(R.string.vault_restore)) }
        }
        if (failed) Text(stringResource(R.string.vault_error))
        names?.forEach { name ->
            TextButton(onClick = { run { vault.cloud(checkNotNull(cloud), name, false, null, null, history, links) } }) { Text(name) }
        }
    }
}

@Composable
internal fun Versions(
    vault: WorkVault, entry: VaultEntry, run: VaultAction, close: () -> Unit, open: (String) -> Unit,
) {
    var selected by remember { mutableStateOf<VaultVersion?>(null) }
    val version = selected
    VaultDialog(R.string.vault_versions, close) {
        if (version == null) {
            entry.versions.asReversed().forEach { v ->
                val n = entry.versions.indexOf(v) + 1
                HubRow(Glyphs.File, "v$n " + v.label,
                    Instant.ofEpochMilli(v.createdAt).toLocalDateTime() + " · " + v.size.fileSizeToString() +
                        if (v.protected) " · " + stringResource(R.string.vault_locked) else "",
                ) { selected = v }
            }
        } else {
            var name by remember(version.id) { mutableStateOf(version.label) }
            var locked by remember(version.id) { mutableStateOf(version.locked) }
            TextButton(onClick = { selected = null }) { Text("‹ " + stringResource(R.string.vault_versions)) }
            Text(version.source, style = MaterialTheme.typography.bodySmall)
            if (version.references.isNotEmpty()) Text(stringResource(R.string.vault_references) + " · " +
                version.references.joinToString())
            VaultField(R.string.workspace_page_name, name) { name = it }
            VaultCheck(stringResource(R.string.vault_locked), locked) { locked = it }
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                TextButton(onClick = { open(version.id) }) { Text(stringResource(R.string.board_label_details)) }
                TextButton(onClick = { run {
                    vault.editVersion(entry.id, version.id) { it.copy(label = name.trim(), locked = locked) }
                } }) { Text(stringResource(R.string.common_save)) }
                if (version.id != entry.version().id) {
                    TextButton(onClick = { run {
                        vault.restore(entry.id, version.id, entry.version().id)
                    } }) { Text(stringResource(R.string.vault_restore)) }
                }
            }
            if (version.id != entry.version().id) Comparison(vault, version, entry.version())
        }
    }
}

@Composable
private fun Comparison(
    vault: WorkVault, old: VaultVersion, next: VaultVersion, base: VaultVersion? = null,
    merge: ((String) -> Unit)? = null,
) {
    var diff by remember(old.id, next.id) { mutableStateOf<ChapterDiff?>(null) }
    var preview by remember(old.id, next.id) { mutableStateOf<String?>(null) }
    var unavailable by remember(old.id, next.id) { mutableStateOf(false) }
    LaunchedEffect(old, next, base) {
        try {
            val before = vault.slice(old)
            val after = vault.slice(next)
            require(!before.truncated && !after.truncated)
            diff = withContext(Dispatchers.Default) { ChapterDiff.of(before.text, after.text) }
            if (merge != null) {
                preview = after.text
                if (base != null) {
                    val initial = vault.slice(base)
                    if (!initial.truncated) withContext(Dispatchers.Default) {
                        val analysis = BookBranchMerge.analyze(initial.text, after.text, before.text)
                        if (!analysis.wholeOnly && analysis.blocks.all { it.defaultChoice != null }) {
                            val choices = analysis.blocks.associate { it.index to checkNotNull(it.defaultChoice) }
                            BookBranchMerge.apply(initial.text, after.text, before.text, choices).text
                        } else null
                    }?.let { preview = it }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) { unavailable = true }
    }
    if (unavailable && diff == null) {
        Text("SHA-256\n${old.hash}\n${next.hash}", style = MaterialTheme.typography.bodySmall)
    }
    diff?.let { result ->
        Text(stringResource(R.string.vault_compare), color = MaterialTheme.colorScheme.primary)
        val changes = result.blocks.filterIsInstance<ChapterDiff.Block.Changed>()
        if (changes.isEmpty()) Text(stringResource(R.string.book_history_same))
        changes.forEach { block -> DiffLines(block.old, block.new, block.spans) }
    }
    if (merge != null) preview?.let { merged ->
        VaultField(R.string.vault_merge, merged, lines = 5) { preview = it }
        TextButton(onClick = { merge(merged) }) { Text(stringResource(R.string.vault_merge)) }
    }
}

@Composable
internal fun VaultConnections(vault: WorkVault, entry: VaultEntry, run: VaultAction, close: () -> Unit) {
    val workspaces by remember(vault) { vault.workspaces.listFlow() }.collectAsStateWithLifecycle(initialValue = emptyList())
    var selected by remember { mutableStateOf<String?>(null) }
    val link = entry.links.firstOrNull { it.id == selected }
    VaultDialog(R.string.vault_links, close) {
        if (link == null) {
            if (entry.links.isEmpty()) Text(stringResource(R.string.work_empty))
            entry.links.forEach { item ->
                val name = workspaces.find { it.id == item.workspaceId }?.name ?: stringResource(R.string.vault_missing)
                HubRow(Glyphs.Terminal, "$name · ${item.path}",
                    stringResource(item.mode.label) + " · " + statusLabel(item)) { selected = item.id }
            }
            TextButton(onClick = { run { vault.transfer.refresh(entry.id) } }) { Text(stringResource(R.string.vault_sync)) }
        } else {
            TextButton(onClick = { selected = null }) { Text("‹ " + stringResource(R.string.vault_links)) }
            Text(workspaces.find { it.id == link.workspaceId }?.name.orEmpty() + " / " + link.path)
            Text(statusLabel(link), color = MaterialTheme.colorScheme.primary)
            if (link.status == LinkStatus.REVIEW) {
                Text(stringResource(R.string.vault_verify))
                TextButton(onClick = { run {
                    vault.transfer.configure(entry, link, false)
                    vault.transfer.enqueue(entry.id)
                } }) { Text(stringResource(R.string.vault_review)) }
            } else if (link.incoming != null) {
                Text(stringResource(R.string.vault_conflict_hint))
                fun resolve(choice: Resolution, text: String? = null) = run {
                    vault.transfer.resolve(entry.id, link.id, entry.version().id, choice, text)
                }
                TextButton(onClick = { resolve(Resolution.LIBRARY) }) { Text(stringResource(R.string.vault_use_local)) }
                TextButton(onClick = { resolve(Resolution.WORKSPACE) }) { Text(stringResource(R.string.vault_use_remote)) }
                TextButton(onClick = { resolve(Resolution.BOTH) }) { Text(stringResource(R.string.vault_keep_both)) }
                Comparison(vault, link.incoming, entry.version(link.versionId),
                    entry.versions.findLast { it.hash == link.base }) { resolve(Resolution.MERGE, it) }
            } else if (!entry.folder && link.continuous) {
                VaultCheck(stringResource(R.string.vault_propagate), link.propagateDelete) {
                    run { vault.transfer.configure(entry, link, it); vault.transfer.enqueue(entry.id) }
                }
            }
            TextButton(onClick = { run { vault.transfer.unlink(entry.id, link.id) } }) {
                Text(stringResource(R.string.vault_unlink))
            }
        }
    }
}
