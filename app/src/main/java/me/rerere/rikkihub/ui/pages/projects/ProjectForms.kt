package me.rerere.rikkihub.ui.pages.projects

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.uuid.Uuid
import me.rerere.ai.provider.ModelType
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.creator.definition.CreatorAssistantDefinition
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.dao.ManagedConversationRow
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.projects.*
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.service.ChatService
import org.koin.compose.koinInject

private fun String.tags() = split(',', '，').map { it.trim() }.filter { it.isNotEmpty() }.distinct()

@Composable
internal fun ProjectView.ProjectEditor(project: WorkProject?) {
    var name by rememberSaveable { mutableStateOf(project?.name.orEmpty()) }
    var description by rememberSaveable { mutableStateOf(project?.description.orEmpty()) }
    var tags by rememberSaveable { mutableStateOf(project?.tags.orEmpty().joinToString()) }
    ProjectForm {
        ProjectHeader(stringResource(if (project == null) R.string.wp_new_project else R.string.wp_edit_project))
        ProjectField(R.string.hub_name, name) { name = it }
        ProjectField(R.string.wp_description, description, 3) { description = it }
        ProjectField(R.string.hub_tag_hint, tags) { tags = it }
        Button(onClick = {
            perform {
                store.saveProject(project?.id, name.trim(), description.trim(), tags.tags())
                back()
            }
        }, enabled = name.isNotBlank(), modifier = Modifier.testTag("project_save")) {
            Text(stringResource(R.string.wp_save))
        }
    }
}

private class StatusForm(status: ProjectStatus, progress: String, done: Long?, total: Long?) {
    var status by mutableStateOf(status)
    var progress by mutableStateOf(progress)
    var done by mutableStateOf(done?.toString().orEmpty())
    var total by mutableStateOf(total?.toString().orEmpty())
    val valid get() = (done.isEmpty() && total.isEmpty()) ||
        ((total.toLongOrNull() ?: 0L) > 0 && (done.toLongOrNull() ?: -1L) in 0L..total.toLong())
}

@Composable
private fun StatusForm.Fields(task: Boolean) {
    ProjectPicker(
        R.string.hub_status,
        ProjectStatus.entries.filter { task || it != ProjectStatus.REVIEW }.map { it to it.label() }, status,
    ) { status = it }
    ProjectField(R.string.wp_progress, progress, 2) { progress = it }
    Row(horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        Box(Modifier.weight(1f)) { ProjectField(R.string.wp_finished_count, done, number = true) { done = it } }
        Box(Modifier.weight(1f)) { ProjectField(R.string.wp_total, total, number = true) { total = it } }
    }
    if (!valid) Text(stringResource(R.string.wp_check_count), color = MaterialTheme.colorScheme.error)
}

@Composable
internal fun ProjectView.TaskEditor(task: ProjectTask?) {
    var projectId by rememberSaveable { mutableStateOf(task?.projectId ?: route.id) }
    var name by rememberSaveable { mutableStateOf(task?.name.orEmpty()) }
    var description by rememberSaveable { mutableStateOf(task?.description.orEmpty()) }
    var tags by rememberSaveable { mutableStateOf(task?.tags.orEmpty().joinToString()) }
    val progress = remember { StatusForm(task?.status ?: ProjectStatus.PENDING, task?.progress.orEmpty(), task?.done, task?.total) }
    ProjectForm {
        ProjectHeader(stringResource(if (task == null) R.string.wp_new_task else R.string.wp_edit_task))
        ProjectPicker(R.string.wp_project, state.projects.map { it.id to it.name }, projectId) { projectId = it }
        ProjectField(R.string.hub_name, name) { name = it }
        ProjectField(R.string.wp_description, description, 2) { description = it }
        ProjectField(R.string.hub_tag_hint, tags) { tags = it }
        progress.Fields(true)
        Button(onClick = {
            perform {
                store.saveTask(
                    task?.id, checkNotNull(projectId), name.trim(), description.trim(), tags.tags(), progress.status,
                    progress.progress, progress.done.toLongOrNull(), progress.total.toLongOrNull(),
                )
                back()
            }
        }, enabled = name.isNotBlank() && progress.valid && projectId != null, modifier = Modifier.testTag("project_task_save")) {
            Text(stringResource(R.string.wp_save))
        }
    }
}

@Composable
internal fun ProjectView.MemberEditor(member: ProjectMember) {
    var signature by rememberSaveable { mutableStateOf(member.signature) }
    var duty by rememberSaveable { mutableStateOf(member.duty) }
    val progress = remember { StatusForm(member.status, member.progress, member.done, member.total) }
    val valid = signature.isNotBlank() && '@' !in signature &&
        state.team(member.taskId).none { it.id != member.id && it.signature.equals(signature.trim(), true) }
    ProjectForm {
        ProjectHeader(stringResource(R.string.wp_edit_member))
        ProjectField(R.string.wp_signature, signature) { signature = it }
        if (!valid) Text(stringResource(R.string.wp_unique), color = MaterialTheme.colorScheme.error)
        ProjectField(R.string.wp_duty, duty, 2) { duty = it }
        progress.Fields(false)
        Button(onClick = {
            perform {
                store.progress(
                    member.id, progress.status, progress.progress, progress.done.toLongOrNull(),
                    progress.total.toLongOrNull(), signature = signature.trim(), duty = duty.trim(),
                )
                back()
            }
        }, enabled = valid && progress.valid) { Text(stringResource(R.string.wp_save)) }
    }
}

@Composable
internal fun ProjectView.JoinTask() {
    val repo = koinInject<ConversationRepository>()
    val initial = route.extra.orEmpty().split(',').filter { Uuid.parseOrNull(it) != null }
    val activeTasks = state.tasks.filterNot { it.archived }.sortedByDescending { it.updatedAt }
    val projects = state.projects.filterNot { it.archived }.sortedByDescending { it.updatedAt }
    var target by rememberSaveable { mutableStateOf(route.id) }
    val taskId = target ?: activeTasks.firstOrNull()?.id
    val task = activeTasks.firstOrNull { it.id == taskId }
    var query by rememberSaveable { mutableStateOf("") }
    var limit by rememberSaveable(query) { mutableIntStateOf(35) }
    val rows by produceState(emptyList<ManagedConversationRow>(), query, limit) {
        value = repo.managedConversationPage(CreatorAssistantDefinition.ID, query, offset = 0, limit = limit)
            .filter { it.deletedAt == null }
    }
    val chat = koinInject<ChatService>()
    val fixed by produceState(emptyMap<String, String>(), route.extra) {
        val known = repo.getActiveConversationSummaries(initial).mapValues { it.value.title }
        value = known + (initial - known.keys).mapNotNull { key ->
            chat.getConversationIfLoaded(Uuid.parse(key))?.takeIf { it.newConversation }?.let { key to it.title }
        }
    }
    val chosen = remember { mutableStateMapOf<String, String>() }
    val previous = remember { mutableMapOf<String, String?>() }
    fun select(id: String, title: String) {
        val current = state.member(id)
        previous[id] = current?.id
        chosen[id] = current?.signature ?: title.replace("@", "").take(36)
    }
    LaunchedEffect(fixed) { fixed.forEach { (id, title) -> if (id !in chosen) select(id, title) } }
    val names = chosen.values.map { it.trim().lowercase() }
    val valid = names.none { it.isBlank() || '@' in it } && names.size == names.distinct().size &&
        state.members.none { it.taskId == taskId && it.conversationId !in chosen && it.signature.lowercase() in names }
    val leaving = chosen.keys.mapNotNull { state.member(it) }
    val moves = leaving.any { it.taskId != taskId }
    var confirm by remember { mutableStateOf(false) }
    var detach by remember { mutableStateOf(false) }
    fun commit() {
        val copy = chosen.mapValues { it.value.trim() }
        perform {
            store.assign(if (detach) null else taskId, copy, previous.toMap())
            back()
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text(stringResource(if (detach) R.string.wp_leave else R.string.wp_move)) },
        text = { Text(stringResource(R.string.wp_move_notice)) },
        confirmButton = { SmallAction(R.string.confirm) { confirm = false; commit() } },
        dismissButton = { SmallAction(R.string.cancel) { confirm = false } },
    )
    LazyColumn(
        Modifier.fillMaxSize().imePadding(), contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        item {
            ProjectHeader(stringResource(R.string.hub_join))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SmallAction(R.string.wp_new_project) { show("newProject") }
                if (projects.isNotEmpty()) SmallAction(R.string.wp_new_task) { show("newTask", projects.first().id) }
            }
            if (activeTasks.isNotEmpty()) ProjectPicker(
                R.string.wp_task, activeTasks.map { t -> t.id to "${state.projects.first { it.id == t.projectId }.name} › ${t.name}" }, taskId,
            ) { target = it }
            if (chosen.isNotEmpty()) Text(stringResource(R.string.wp_selected, chosen.size), color = MaterialTheme.colorScheme.primary)
        }
        items(chosen.keys.toList(), key = { "edit-$it" }) { id ->
            val original = state.member(id)
            val title = fixed[id] ?: rows.firstOrNull { it.id == id }?.title.orEmpty()
            if (original != null) Text("${state.task(original.taskId).name} › ${original.signature}", style = MaterialTheme.typography.bodySmall)
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    OutlinedTextField(chosen[id].orEmpty(), { chosen[id] = it }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text(stringResource(R.string.wp_signature) + " · " + title, maxLines = 1) })
                }
                SmallAction(R.string.wp_remove) { chosen.remove(id) }
            }
        }
        item {
            if (!valid) Text(stringResource(R.string.wp_unique), color = MaterialTheme.colorScheme.error)
            if (chosen.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = { detach = false; if (moves) confirm = true else commit() }, enabled = valid && task != null) {
                    Text(stringResource(R.string.hub_join))
                }
                if (leaving.isNotEmpty()) SmallAction(R.string.wp_leave) { detach = true; confirm = true }
            }
            ProjectField(R.string.wp_filter_chats, query) { query = it }
        }
        items(rows, key = { it.id }) { row ->
            val member = state.member(row.id)
            ProjectToggle(
                listOfNotNull(row.title.ifBlank { row.id.take(8) }, member?.let { state.task(it.taskId).name }).joinToString(" · "),
                row.id in chosen,
            ) { checked -> if (checked) select(row.id, row.title) else chosen.remove(row.id) }
        }
        if (rows.size == limit) item { SmallAction(R.string.hub_load) { limit += 35 } }
    }
}

@Composable
internal fun ProjectView.NewChats(task: ProjectTask) {
    val settings by koinInject<SettingsStore>().settingsFlow.collectAsStateWithLifecycle()
    val repo = koinInject<WorkspaceRepository>()
    val spaces by remember(repo) { repo.listFlow() }.collectAsStateWithLifecycle(emptyList())
    val assistants = settings.assistants.filter { it.enabled && !CreatorAssistantDefinition.isCreator(it.id) }
    val source = assistants.firstOrNull { it.id == settings.assistantId } ?: assistants.firstOrNull() ?: return
    fun newDraft() = ProjectStore.NewChat("", "", "", source.id, null, source.workspaceId, null, false)
    val drafts = remember { mutableStateListOf(newDraft()) }
    val names = drafts.map { it.signature.trim().lowercase() }
    val duplicates = names.distinct().size != names.size || state.team(task.id).any { it.signature.lowercase() in names }
    val modelOptions = settings.providers.filter { it.enabled }.flatMap { p ->
        p.models.filter { it.type == ModelType.CHAT }.map { it.id to "${p.name} · ${it.displayName.ifBlank { it.modelId }}" }
    }
    val default = stringResource(R.string.wp_follow)
    ProjectForm {
        ProjectHeader(stringResource(R.string.wp_new_chat))
        drafts.forEachIndexed { index, d ->
            ProjectHeader("${task.name} · ${index + 1}") {
                if (drafts.size > 1) SmallAction(R.string.wp_remove) { drafts.removeAt(index) }
            }
            ProjectField(R.string.wp_signature, d.signature) { drafts[index] = d.copy(signature = it) }
            ProjectField(R.string.wp_duty, d.duty) { drafts[index] = d.copy(duty = it) }
            ProjectPicker(R.string.wp_assistant, assistants.map { it.id to it.name.ifBlank { default } }, d.assistantId) {
                drafts[index] = d.copy(assistantId = it, workspaceId = assistants.first { a -> a.id == it }.workspaceId)
            }
            ProjectPicker(R.string.wp_model, listOf(null to default) + modelOptions, d.modelId) {
                drafts[index] = d.copy(modelId = it)
            }
            ProjectPicker(R.string.wp_mode, listOf(null to default) + CollaborationMode.entries.map { it to it.name }, d.mode) {
                drafts[index] = d.copy(mode = it)
            }
            ProjectPicker(R.string.wp_workspace, listOf(null to stringResource(R.string.wp_none)) +
                spaces.map { Uuid.parse(it.id) to it.name }, d.workspaceId) { drafts[index] = d.copy(workspaceId = it) }
            if (assistants.find { it.id == d.assistantId }?.workspaceId != d.workspaceId) {
                Text(stringResource(R.string.wp_clone_notice), style = MaterialTheme.typography.bodySmall)
            }
            ProjectField(R.string.wp_brief, d.brief, 3) { drafts[index] = d.copy(brief = it) }
            ProjectToggle(stringResource(R.string.wp_start_now), d.start) { drafts[index] = d.copy(start = it) }
        }
        if (duplicates) Text(stringResource(R.string.wp_unique), color = MaterialTheme.colorScheme.error)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            SmallAction(R.string.wp_add_chat) { drafts.add(newDraft()) }
            Button(onClick = {
                val creations = drafts.map { it.copy(signature = it.signature.trim()) }
                perform { store.createChats(task.id, creations); back() }
            }, enabled = !duplicates && names.all { it.isNotBlank() && '@' !in it }) {
                Text(stringResource(R.string.wp_create, drafts.size))
            }
        }
    }
}
