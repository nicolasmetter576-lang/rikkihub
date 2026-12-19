package me.rerere.rikkihub.ui.pages.projects

import me.rerere.rikkihub.ui.components.ai.ModelListSheet
import me.rerere.rikkihub.ui.components.ai.rememberModelListState
import me.rerere.rikkihub.ui.components.ai.selectionLabel
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.data.datastore.chatEffort
import me.rerere.rikkihub.data.datastore.acceptsSavedSelection
import androidx.compose.material3.TextButton
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.Saver
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlin.uuid.Uuid
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.ModelType
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.creator.definition.CreatorAssistantDefinition
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.projects.*
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.pages.chat.label
import me.rerere.rikkihub.ui.pages.work.WorkHeading
import me.rerere.rikkihub.ui.pages.work.workChatTitle
import java.time.Instant
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.Glyphs
import org.koin.compose.koinInject

private fun String.tags() = split(',', '，').map { it.trim() }.filter { it.isNotEmpty() }.distinct()

@Composable
internal fun ProjectView.ProjectEditor(project: WorkProject?) {
    var name by rememberSaveable { mutableStateOf(project?.name.orEmpty()) }
    var description by rememberSaveable { mutableStateOf(project?.description.orEmpty()) }
    var tags by rememberSaveable { mutableStateOf(project?.tags.orEmpty().joinToString()) }
    val saved = FormBack(name != project?.name.orEmpty() || description != project?.description.orEmpty() || tags != project?.tags.orEmpty().joinToString())
    WorkHeading(stringResource(if (project == null) R.string.wp_new_project else R.string.wp_edit_project), search = false)
    ProjectForm {
        ProjectField(R.string.hub_name, name) { name = it }
        ProjectField(R.string.wp_description, description, 3) { description = it }
        ProjectField(R.string.hub_tag_hint, tags) { tags = it }
        Button(onClick = {
            perform {
                store.saveProject(project?.id, name.trim(), description.trim(), tags.tags())
                saved()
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

    companion object {
        val saver = Saver<StatusForm, List<String>>(
            save = { listOf(it.status.name, it.progress, it.done, it.total) },
            restore = { StatusForm(ProjectStatus.valueOf(it[0]), it[1], it[2].toLongOrNull(), it[3].toLongOrNull()) },
        )
    }
}

@Composable
private fun StatusForm.Fields(task: Boolean) {
    if (!task) ProjectPicker(
        R.string.hub_status,
        ProjectStatus.entries.filter { it != ProjectStatus.REVIEW }.map { it to it.label() }, status,
    ) { status = it }
    ProjectField(R.string.wp_progress, progress, 2) { progress = it }
    Row(horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        Box(Modifier.weight(1f)) { ProjectField(R.string.wp_finished_count, done, number = true) { done = it } }
        Box(Modifier.weight(1f)) { ProjectField(R.string.wp_total, total, number = true) { total = it } }
    }
    if (!valid) Text(stringResource(R.string.wp_check_count), color = MaterialTheme.colorScheme.error)
}

private const val CREATE = "new"

@Composable
private fun ProjectView.ProjectChoice(
    project: String?, newName: String, choose: (String?) -> Unit, rename: (String) -> Unit,
) {
    val existing = state.projects.filter { !it.archived || it.id == project }
    if (existing.isNotEmpty()) ProjectPicker(
        R.string.wp_project,
        existing.map { it.id to it.name } + (CREATE to stringResource(R.string.wp_new_project)),
        project, choose,
    )
    if (project == CREATE) ProjectField(R.string.wp_project_name, newName, onChange = rename)
}

private fun ProjectState.initialProject(): String? {
    val available = projects.filterNot { it.archived }
    return if (available.isEmpty()) CREATE else available.singleOrNull()?.id
}

@Composable
internal fun ProjectView.TaskEditor(task: ProjectTask?) {
    val first = task?.projectId ?: route.id ?: state.initialProject()
    var projectId by rememberSaveable { mutableStateOf(first) }
    var newName by rememberSaveable { mutableStateOf("") }
    var name by rememberSaveable { mutableStateOf(task?.name.orEmpty()) }
    var description by rememberSaveable { mutableStateOf(task?.description.orEmpty()) }
    var tags by rememberSaveable { mutableStateOf(task?.tags.orEmpty().joinToString()) }
    val progress = rememberSaveable(saver = StatusForm.saver) {
        StatusForm(task?.status ?: ProjectStatus.PENDING, task?.progress.orEmpty(), task?.done, task?.total)
    }
    val saved = FormBack(
        name != task?.name.orEmpty() || newName.isNotEmpty() || projectId != first ||
            description != task?.description.orEmpty() || tags != task?.tags.orEmpty().joinToString() ||
            progress.progress != task?.progress.orEmpty() || progress.done != task?.done?.toString().orEmpty() ||
            progress.total != task?.total?.toString().orEmpty(),
    )
    WorkHeading(stringResource(if (task == null) R.string.wp_new_task else R.string.wp_edit_task),
        state.projects.find { it.id == route.id }?.name, search = false)
    ProjectForm {
        if (task != null || route.id == null) ProjectChoice(projectId, newName, { projectId = it }, { newName = it })
        ProjectField(R.string.wp_task_name, name) { name = it }
        if (task != null) {
            ProjectField(R.string.wp_task_summary, description, 3) { description = it }
            ProjectField(R.string.hub_tag_hint, tags) { tags = it }
            progress.Fields(true)
        }
        Button(onClick = {
            val project = if (projectId == CREATE) WorkProject(name = newName.trim()) else null
            perform {
                store.saveTask(
                    task?.id, project?.id ?: checkNotNull(projectId), name.trim(), description.trim(), tags.tags(),
                    progress.progress, progress.done.toLongOrNull(), progress.total.toLongOrNull(), project,
                )
                saved()
            }
        }, enabled = name.isNotBlank() && progress.valid && projectId != null && (projectId != CREATE || newName.isNotBlank()),
            modifier = Modifier.testTag("project_task_save")) {
            Text(stringResource(if (task == null) R.string.wp_new_task else R.string.wp_save))
        }
    }
}

@Composable
internal fun ProjectView.MemberEditor(member: ProjectMember) {
    var signature by rememberSaveable { mutableStateOf(member.signature) }
    var duty by rememberSaveable { mutableStateOf(member.duty) }
    val progress = rememberSaveable(saver = StatusForm.saver) {
        StatusForm(member.status, member.progress, member.done, member.total)
    }
    val valid = validSignature(signature.trim()) &&
        state.team(member.taskId).none { it.id != member.id && it.signature.equals(signature.trim(), true) }
    val saved = FormBack(
        signature != member.signature || duty != member.duty || progress.progress != member.progress ||
            progress.status != member.status || progress.done != member.done?.toString().orEmpty() ||
            progress.total != member.total?.toString().orEmpty(),
    )
    WorkHeading(stringResource(R.string.wp_edit_member), member.signature, search = false)
    ProjectForm {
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
                saved()
            }
        }, enabled = valid) { Text(stringResource(R.string.wp_save)) }
    }
}

@Serializable
private data class JoinChoice(
    val id: String, val title: String, val name: String, val previous: String?, val generation: Long, val created: Long,
)

internal inline fun <reified T> draftSaver() = Saver<T, String>(
    save = { Json.encodeToString(it) }, restore = { Json.decodeFromString<T>(it) },
)

@Composable
internal fun ProjectView.JoinTask() {
    val repo = koinInject<ConversationRepository>()
    val chat = koinInject<ChatService>()
    val nav = LocalNavController.current
    val context = LocalContext.current
    val initial = remember(route.extra) { route.extra.orEmpty().split(',').filter { Uuid.parseOrNull(it) != null }.distinct() }
    val fixed = initial.isNotEmpty()
    val scope = state.projects.firstOrNull { it.id == route.id }
    val knownTask = state.tasks.firstOrNull { it.id == route.id }
    val options = state.tasks.filter { !it.archived && (scope == null || scope.id == it.projectId) }
        .filterNot { t -> state.projects.any { it.id == t.projectId && it.archived } }
        .sortedByDescending { it.updatedAt }
    var target by rememberSaveable { mutableStateOf(knownTask?.id ?: CREATE.takeIf { options.isEmpty() }) }
    var projectId by rememberSaveable { mutableStateOf(scope?.id ?: state.initialProject()) }
    var projectName by rememberSaveable { mutableStateOf("") }
    var taskName by rememberSaveable { mutableStateOf("") }
    val task = state.tasks.firstOrNull { it.id == target }
    var query by rememberSaveable { mutableStateOf("") }
    var limit by rememberSaveable(query) { mutableIntStateOf(35) }
    var chosen by rememberSaveable(stateSaver = draftSaver<List<JoinChoice>>()) { mutableStateOf(emptyList()) }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var loadedSelection by remember { mutableStateOf(false) }
    val rows by produceState(emptyList<JoinChoice>(), query, limit) {
        val ids = if (fixed) initial else repo.managedConversationPage(CreatorAssistantDefinition.ID, query, offset = 0, limit = limit)
            .filter { it.deletedAt == null }.map { it.id }
        val summaries = repo.getActiveConversationSummaries(ids)
        value = ids.mapNotNull { id ->
            val row = summaries[id]
            val loaded = if (row == null) chat.getConversationIfLoaded(Uuid.parse(id))?.takeIf { it.newConversation } else null
            if (row == null && loaded == null) return@mapNotNull null
            val member = state.member(id)
            val title = row?.title ?: checkNotNull(loaded).title
            val created = row?.createAt ?: checkNotNull(loaded).createAt.toEpochMilli()
            JoinChoice(
                id, context.workChatTitle(title, Instant.ofEpochMilli(created)),
                member?.signature ?: title.replace("@", "").take(36).ifBlank { context.getString(R.string.favorite_page_untitled_conversation) },
                member?.id, row?.generation ?: checkNotNull(loaded).generation, created,
            )
        }
        if (fixed && chosen.isEmpty()) chosen = value
        loadedSelection = true
    }
    if (fixed && (!loadedSelection || rows.size != initial.size)) {
        WorkHeading(stringResource(R.string.hub_join), search = false)
        if (!loadedSelection) LinearProgressIndicator(Modifier.fillMaxWidth())
        else ProjectForm {
            Text(stringResource(R.string.wp_missing_chats), color = MaterialTheme.colorScheme.error)
            SmallAction(R.string.back) { back() }
        }
        return
    }
    val active = chosen.filter { task == null || state.member(it.id)?.taskId != task.id }
    val moving = if (target == null) emptyList() else active.mapNotNull { state.member(it.id) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val busy by produceState(emptySet<String>(), moving.map { it.id }, lifecycle) {
        value = emptySet()
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            for (member in moving) launch {
                val id = Uuid.parse(member.conversationId)
                chat.getGenerationJobStateFlow(id).collect {
                    value = if (chat.drawerConversationBusy(id) || store.awaitingTool(member)) value + member.id else value - member.id
                }
            }
        }
    }
    val blocked = moving.firstOrNull { it.id in busy }
    val members = task?.let { state.team(it.id) }.orEmpty()
    val duplicate = stringResource(R.string.wp_unique)
    fun nameError(item: JoinChoice): String? {
        val name = item.name.trim()
        if (!validSignature(name)) return duplicate
        val conflict = members.find { it.signature.equals(name, ignoreCase = true) }?.signature
            ?: active.find { it.id != item.id && it.name.trim().equals(name, ignoreCase = true) }?.title
        return conflict?.let { context.getString(R.string.wp_conflicting_name, it) }
    }
    val invalid = active.firstOrNull { nameError(it) != null }
    val new = target == CREATE
    val ready = task != null || new && projectId != null && (projectId != CREATE || projectName.isNotBlank()) && taskName.isNotBlank()
    val canJoin = ready && active.isNotEmpty() && invalid == null && blocked == null && (!fixed || chosen.size == initial.size)
    val saved = FormBack(projectName.isNotEmpty() || taskName.isNotEmpty())
    WorkHeading(
        stringResource(if (knownTask != null) R.string.wp_add_existing else R.string.hub_join),
        knownTask?.name ?: scope?.name, search = false,
    )
    chosen.find { it.id == editing }?.let { item ->
        var name by rememberSaveable(item.id) { mutableStateOf(item.name) }
        val error = nameError(item.copy(name = name))
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text(item.title) },
            text = {
                Column {
                    ProjectField(R.string.wp_signature, name) { name = it }
                    if (error != null) Text(error, color = MaterialTheme.colorScheme.error)
                    else Text(stringResource(R.string.wp_mention_example, name.trim()), style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { SmallAction(R.string.wp_save, error == null) {
                chosen = chosen.map { if (it.id == item.id) it.copy(name = name.trim()) else it }
                editing = null
            } },
            dismissButton = { SmallAction(R.string.cancel) { editing = null } },
        )
    }
    Column(Modifier.fillMaxSize().imePadding().padding(horizontal = 14.dp)) {
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(vertical = 6.dp)) {
            if (knownTask == null && options.isNotEmpty()) item {
                ProjectPicker(
                    R.string.wp_join_to,
                    options.map { t -> t.id to (if (scope == null) state.projects.first { it.id == t.projectId }.name + " › " else "") + t.name } +
                        (CREATE to stringResource(R.string.wp_new_task)),
                    target,
                ) { target = it }
            }
            if (new) item {
                if (scope == null) ProjectChoice(projectId, projectName, { projectId = it }, { projectName = it })
                ProjectField(R.string.wp_task_name, taskName) { taskName = it }
            }
            if (!fixed) item { ProjectField(R.string.wp_filter_chats, query) { query = it } }
            items(if (fixed) chosen else rows, key = { it.id }) { row ->
                val item = chosen.find { it.id == row.id }
                val member = state.member(row.id)
                val already = task != null && member?.taskId == task.id
                val issue = if (already) null else item?.let(::nameError)
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(enabled = !already) {
                        when {
                            fixed -> editing = row.id
                            item == null -> chosen = chosen + row.copy(previous = member?.id, name = member?.signature ?: row.name)
                            else -> chosen = chosen - item
                        }
                    },
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (!fixed) Checkbox(checked = item != null || already, onCheckedChange = null, enabled = !already)
                    Column(Modifier.weight(1f)) {
                        Text(row.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val hint = when {
                            already -> stringResource(R.string.wp_already)
                            issue != null -> issue
                            item != null -> stringResource(R.string.wp_named, item.name)
                            member != null -> state.task(member.taskId).name
                            else -> stringResource(R.string.wp_none)
                        }
                        Text(hint, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            color = if (issue == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
                    }
                    if (item != null && !already) SmallAction(R.string.edit) { editing = item.id }
                }
            }
            if (!fixed && rows.size == limit) item { SmallAction(R.string.hub_load) { limit += 35 } }
        }
        if (moving.isNotEmpty()) {
            val origins = moving.joinToString { context.getString(R.string.wp_will_leave, it.signature, state.task(it.taskId).name) }
            Text(origins + " " + stringResource(R.string.wp_move_notice), style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.heightIn(max = 96.dp).verticalScroll(rememberScrollState()))
        }
        if (blocked != null) {
            Text(stringResource(R.string.wp_move_busy), style = MaterialTheme.typography.bodySmall)
            SmallAction(R.string.wp_open_chat) { nav.navigate(Screen.Chat(blocked.conversationId)) }
        }
        if (invalid != null) TextButton({ editing = invalid.id }) {
            Text(invalid.title + " · " + nameError(invalid), color = MaterialTheme.colorScheme.error)
        }
        Button(
            onClick = {
                val project = if (new && projectId == CREATE) WorkProject(name = projectName.trim()) else null
                val fresh = if (new) ProjectTask(projectId = project?.id ?: checkNotNull(projectId), name = taskName.trim()) else null
                val to = fresh ?: checkNotNull(task)
                perform {
                    store.assign(to.id, active.associate { it.id to it.name.trim() }, active.associate { it.id to it.previous },
                        active.associate { it.id to (it.generation to it.created) }, fresh, project)
                    Toast.makeText(context, context.getString(R.string.wp_joined, to.name), Toast.LENGTH_SHORT).show()
                    saved()
                }
            },
            enabled = canJoin, modifier = Modifier.fillMaxWidth().testTag("project_join"),
        ) {
            Text(when {
                target == null -> stringResource(R.string.wp_choose_task)
                !fixed && active.isEmpty() -> stringResource(R.string.wp_choose_chat)
                moving.isNotEmpty() -> stringResource(R.string.wp_move_join)
                new -> stringResource(R.string.wp_create_join)
                fixed && active.isEmpty() -> stringResource(R.string.wp_already)
                fixed -> stringResource(R.string.wp_join_named, task?.name.orEmpty())
                else -> stringResource(R.string.wp_join_count, active.size)
            })
        }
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
    val context = LocalContext.current
    var drafts by rememberSaveable(stateSaver = draftSaver<List<ProjectStore.NewChat>>()) { mutableStateOf(listOf(newDraft())) }
    var expanded by rememberSaveable { mutableIntStateOf(-1) }
    val default = stringResource(R.string.wp_follow)
    val names = drafts.map { it.signature.trim() }
    val team = state.team(task.id)
    val duplicate = names.map { name ->
        name.isNotEmpty() && (names.count { it.equals(name, true) } > 1 || team.any { it.signature.equals(name, true) })
    }
    val saved = FormBack(drafts != listOf(newDraft()))
    WorkHeading(stringResource(R.string.wp_new_chat), task.name, search = false)
    ProjectForm {
        drafts.forEachIndexed { index, d ->
            fun update(next: ProjectStore.NewChat) {
                drafts = drafts.toMutableList().apply { this[index] = next }
            }
            if (drafts.size > 1) ProjectHeader("${stringResource(R.string.hub_chats)} ${index + 1}") {
                SmallAction(R.string.wp_remove) {
                    drafts = drafts.toMutableList().apply { removeAt(index) }
                    expanded = -1
                }
            }
            ProjectField(R.string.wp_signature, d.signature) { update(d.copy(signature = it)) }
            if (duplicate[index] || names[index].isNotEmpty() && !validSignature(names[index])) {
                Text(stringResource(R.string.wp_unique), color = MaterialTheme.colorScheme.error)
            } else if (names[index].isNotEmpty()) {
                Text(stringResource(R.string.wp_mention_example, names[index]), style = MaterialTheme.typography.bodySmall)
            }
            ProjectField(R.string.wp_duty, d.duty) { update(d.copy(duty = it)) }
            ProjectField(R.string.wp_brief, d.brief, 2) { update(d.copy(brief = it)) }
            ProjectPicker(R.string.wp_assistant, assistants.map { it.id to it.name.ifBlank { default } }, d.assistantId) {
                update(d.copy(assistantId = it, workspaceId = assistants.first { a -> a.id == it }.workspaceId))
            }
            val assistant = assistants.find { it.id == d.assistantId }
            val activeId = d.modelId ?: assistant?.chatModelId ?: settings.chatModelId
            val effort = if (d.modelId != null) d.cliEffort else assistant?.let { settings.chatEffort(it) }
            val selected = settings.findModelById(activeId)
            val provider = selected?.findProvider(settings.providers, checkOverwrite = false)
            val model = if (selected != null && provider != null && provider.acceptsSavedSelection) {
                provider.name + " · " + selected.selectionLabel(settings.providers, effort)
            } else default
            val mode = d.mode?.label ?: assistant?.collaboration?.mode?.label ?: default
            val space = spaces.find { it.id == d.workspaceId?.toString() }?.name ?: stringResource(R.string.wp_none)
            Row(
                Modifier.fillMaxWidth().clickable { expanded = if (expanded == index) -1 else index }.padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("$model · $mode · $space", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                GlyphIcon(if (expanded == index) Glyphs.Collapse else Glyphs.Expand, stringResource(R.string.settings), size = 16.dp)
            }
            if (expanded == index) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.wp_model))
                    val picker = rememberModelListState(d.modelId, settings.providers, ModelType.CHAT)
                    TextButton(onClick = picker::open, modifier = Modifier.weight(1f)) {
                        Text(if (d.modelId == null) default else model, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                    }
                    if (d.modelId != null) SmallAction(R.string.wp_follow) {
                        update(d.copy(modelId = null, cliEffort = null))
                    }
                    ModelListSheet(picker, currentCliEffort = d.cliEffort, onSelectWithEffort = { chosen, level ->
                        update(d.copy(modelId = chosen.id, cliEffort = level))
                    })
                }
                ProjectPicker(R.string.wp_mode, listOf(null to default) + CollaborationMode.entries.map { it to it.label }, d.mode) {
                    update(d.copy(mode = it))
                }
                ProjectPicker(R.string.wp_workspace, listOf(null to stringResource(R.string.wp_none)) +
                    spaces.map { Uuid.parse(it.id) to it.name }, d.workspaceId) { update(d.copy(workspaceId = it)) }
            }
            if (assistant?.workspaceId != d.workspaceId) Text(stringResource(R.string.wp_clone_notice), style = MaterialTheme.typography.bodySmall)
            ProjectToggle(stringResource(R.string.wp_start_now), d.start) { update(d.copy(start = it)) }
            if (d.start && d.brief.isBlank()) Text(store.initialText(d.brief, d.duty), style = MaterialTheme.typography.bodyMedium)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            SmallAction(R.string.wp_add_chat) { drafts = drafts + newDraft() }
            Button(onClick = {
                val creations = drafts.map { it.copy(signature = it.signature.trim()) }
                perform {
                    val failed = store.createChats(task.id, creations)
                    val result = if (failed.isEmpty()) context.getString(R.string.wp_created, creations.size)
                        else context.getString(R.string.wp_send_failed, creations.size, failed.joinToString())
                    Toast.makeText(context, result, Toast.LENGTH_LONG).show()
                    saved()
                }
            }, enabled = duplicate.none { it } && names.all(::validSignature)) {
                Text(stringResource(R.string.wp_create, drafts.size))
            }
        }
    }
}
