package me.rerere.rikkihub.ui.pages.projects

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.projects.*
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.vault.WorkVault
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.pages.work.HubHeading
import me.rerere.rikkihub.ui.pages.work.HubRow
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.Glyphs
import org.koin.compose.koinInject

internal class ProjectView(
    val route: Screen.Work,
    val current: Screen.Work,
    val store: ProjectStore,
    val state: ProjectState,
    val open: (Screen.Work) -> Unit,
    val back: () -> Unit,
    val perform: (suspend () -> Unit) -> Unit,
) {
    fun show(target: String, id: String? = null, extra: String? = null) =
        open(Screen.Work(tab = "projects", target = target, id = id, extra = extra))
}

@Composable
internal fun ProjectPane(
    route: Screen.Work,
    open: (Screen.Work) -> Unit,
    onBack: () -> Unit,
    current: Screen.Work = route,
) {
    val store = koinInject<ProjectStore>()
    val state by store.state.collectAsStateWithLifecycle()
    val error by store.failure.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var running by remember { mutableStateOf(false) }
    val page = ProjectView(route, current, store, state, open, onBack) { action ->
        if (!running) scope.launch {
            running = true
            try {
                action()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (ex: Exception) {
                Toast.makeText(context, ex.message ?: context.getString(R.string.wp_unavailable), Toast.LENGTH_LONG).show()
            } finally {
                running = false
            }
        }
    }
    val loaded by produceState(false, store) { store.ready(); value = true }
    if (!loaded) return
    if (error != null) {
        ProjectForm {
            Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
            Button({ scope.launch { store.reload() } }) { Text(stringResource(R.string.wp_retry)) }
        }
        return
    }
    val task = state.tasks.find { it.id == route.id }
    val project = state.projects.find { it.id == route.id }
    val member = state.member(route.id.orEmpty())
    val post = state.posts.find { it.id == route.id }
    with(page) {
        when (route.target) {
            null -> ProjectList()
            "project" -> if (project != null) ProjectDetails(project) else Missing()
            "newProject" -> ProjectEditor(null)
            "editProject" -> if (project != null) ProjectEditor(project) else Missing()
            "newTask" -> TaskEditor(null)
            "editTask" -> if (task != null) TaskEditor(task) else Missing()
            "task" -> if (task != null) TaskDetails(task) else Missing()
            "member" -> if (member != null) MemberDetails(member) else Missing()
            "editMember" -> if (member != null) MemberEditor(member) else Missing()
            "join" -> JoinTask()
            "createMember" -> if (task != null) NewChats(task) else Missing()
            "books" -> if (project != null) ProjectDirectory(project) else Missing()
            "board", "read" -> if (task != null) TaskBoard(task) else Missing()
            "post" -> if (post != null) PostPage(post) else Missing()
            "history" -> if (task != null) BoardHistory(task) else Missing()
            "write" -> if (task != null) PostForm(task, null) else Missing()
            "editPost" -> if (post != null) PostForm(state.task(post.taskId), post) else Missing()
            "settings" -> if (task != null) RulesForm(task) else Missing()
            else -> Missing()
        }
    }
}

@Composable
private fun Missing() {
    Text(stringResource(R.string.wp_unavailable), Modifier.padding(16.dp))
}

@Composable
internal fun ProjectForm(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp), content = content,
    )
}

@Composable
internal fun ProjectHeader(title: String, actions: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        actions()
    }
}

@Composable
internal fun SmallAction(label: Int, enabled: Boolean = true, onClick: () -> Unit) {
    TextButton(
        onClick = onClick, enabled = enabled, contentPadding = PaddingValues(horizontal = 7.dp, vertical = 3.dp),
    ) { Text(stringResource(label), style = MaterialTheme.typography.labelLarge) }
}

@Composable
internal fun ProjectField(label: Int, value: String, lines: Int = 1, number: Boolean = false, onChange: (String) -> Unit) {
    OutlinedTextField(
        value, { text -> if (!number || text.isEmpty() || text.toLongOrNull()?.let { it >= 0 } == true) onChange(text) },
        modifier = Modifier.fillMaxWidth(), label = { Text(stringResource(label)) },
        minLines = lines, singleLine = lines == 1,
        keyboardOptions = if (number) KeyboardOptions(keyboardType = KeyboardType.Number) else KeyboardOptions.Default,
    )
}

@Composable
internal fun ProjectToggle(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable { onChange(!checked) }.padding(vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Checkbox(checked, onCheckedChange = null)
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun <T> ProjectPicker(
    label: Int,
    options: List<Pair<T, String>>,
    selected: T,
    onChange: (T) -> Unit,
) {
    var choosing by rememberSaveable { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().clickable { choosing = true }.padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(stringResource(label), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(options.find { it.first == selected }?.second.orEmpty(), Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
        GlyphIcon(Glyphs.Expand, null, size = 16.dp)
    }
    if (choosing) {
        var filter by rememberSaveable { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { choosing = false },
            title = { Text(stringResource(label)) },
            text = {
                Column {
                    if (options.size > 9) ProjectField(R.string.wp_filter, filter) { filter = it }
                    LazyColumn(Modifier.heightIn(max = 390.dp)) {
                        items(options.filter { it.second.contains(filter, ignoreCase = true) }) { (key, value) ->
                            Row(
                                Modifier.fillMaxWidth().clickable { onChange(key); choosing = false }.padding(vertical = 11.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(key == selected, onClick = null)
                                Text(value)
                            }
                        }
                    }
                }
            },
            confirmButton = { SmallAction(R.string.cancel) { choosing = false } },
        )
    }
}

@Composable
internal fun ProjectStatus.label() = stringResource(when (this) {
    ProjectStatus.PENDING -> R.string.wp_pending
    ProjectStatus.ACTIVE -> R.string.hub_running
    ProjectStatus.WAITING -> R.string.wp_waiting
    ProjectStatus.BLOCKED -> R.string.hub_blocked
    ProjectStatus.REVIEW -> R.string.wp_review
    ProjectStatus.COMPLETED -> R.string.wp_completed
    ProjectStatus.PAUSED -> R.string.wp_paused
})

@Composable
private fun ProgressLabel(status: ProjectStatus) {
    val color = when (status) {
        ProjectStatus.BLOCKED -> MaterialTheme.colorScheme.error
        ProjectStatus.REVIEW -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.primary
    }
    Text(status.label(), color = color, style = MaterialTheme.typography.labelMedium)
}

@Composable
private fun ProgressMeter(done: Long?, total: Long?) {
    if (total != null && total > 0 && done != null) {
        val ratio = done.toFloat() / total
        Row(Modifier.padding(vertical = 7.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            LinearProgressIndicator(progress = { ratio }, modifier = Modifier.weight(1f))
            Text("$done / $total · ${(ratio * 100).toInt()}%", style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun ProjectView.TaskLink(task: ProjectTask) {
    val team = state.team(task.id)
    val hint = task.progress.ifBlank { task.description }.ifBlank {
        if (team.isEmpty()) stringResource(R.string.wp_no_chats) else
            stringResource(R.string.wp_members_count, team.count { it.status == ProjectStatus.COMPLETED }, team.size)
    }
    HubRow(Glyphs.Work, task.name, hint, { ProgressLabel(task.status) }) { show("task", task.id) }
}

@Composable
private fun ProjectView.ProjectList() {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val titles = listOf(R.string.hub_projects, R.string.hub_tasks, R.string.hub_archive)
    val projects = state.projects.filter { it.archived == (tab == 2) }
        .sortedWith(compareByDescending<WorkProject> { it.pinned }.thenByDescending { it.updatedAt })
    val tasks = state.tasks.filter { it.archived == (tab == 2) }
        .sortedWith(compareByDescending<ProjectTask> { it.pinned }.thenByDescending { it.updatedAt })
    LazyColumn(Modifier.fillMaxSize().testTag("work_projects"), contentPadding = PaddingValues(14.dp, 6.dp)) {
        item {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                titles.forEachIndexed { i, text -> FilterChip(tab == i, { tab = i }, { Text(stringResource(text)) }) }
            }
            if (tab != 2) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                SmallAction(R.string.wp_new_project) { show("newProject") }
                if (projects.isNotEmpty()) SmallAction(R.string.wp_new_task) { show("newTask", projects.first().id) }
                SmallAction(R.string.hub_join) { show("join") }
            }
        }
        if (tab != 1) items(projects, key = { it.id }) { project ->
            val owned = state.tasks.filter { it.projectId == project.id }
            HubRow(
                Glyphs.Work, project.name, project.description.ifBlank { project.tags.joinToString() },
                { Text(if (owned.isEmpty()) stringResource(R.string.wp_no_tasks) else
                    stringResource(R.string.wp_tasks_count, owned.count { it.status == ProjectStatus.COMPLETED }, owned.size),
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary) },
            ) { show("project", project.id) }
        }
        if (tab == 1) {
            for (parent in projects) {
                item { ProjectHeader(parent.name) { SmallAction(R.string.wp_new_task) { show("newTask", parent.id) } } }
                items(tasks.filter { it.projectId == parent.id }, key = { it.id }) { TaskLink(it) }
            }
        } else {
            val shown = if (tab == 2) tasks else tasks.filter { it.status == ProjectStatus.REVIEW || it.requestedBy != null }
            if (shown.isNotEmpty() && tab == 0) item { HubHeading(R.string.hub_review) }
            items(shown, key = { it.id }) { TaskLink(it) }
        }
        if (projects.isEmpty() && tasks.isEmpty()) item {
            Text(stringResource(if (tab == 2) R.string.wp_empty_history else R.string.wp_intro),
                Modifier.padding(vertical = 16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ProjectView.ProjectDetails(project: WorkProject) {
    val tasks = state.tasks.filter { it.projectId == project.id }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(14.dp, 6.dp)) {
        item {
            ProjectHeader(project.name) { SmallAction(R.string.edit) { show("editProject", project.id) } }
            if (project.description.isNotBlank()) Text(project.description)
            HubRow(Glyphs.Notes, stringResource(R.string.wp_directory), stringResource(R.string.wp_structure)) { show("books", project.id) }
            ProjectHeader(if (tasks.isEmpty()) stringResource(R.string.wp_no_tasks) else
                stringResource(R.string.wp_tasks_count, tasks.count { it.status == ProjectStatus.COMPLETED }, tasks.size)) {
                SmallAction(R.string.wp_new_task) { show("newTask", project.id) }
            }
        }
        items(tasks, key = { it.id }) { TaskLink(it) }
        item {
            if (tasks.isNotEmpty()) SmallAction(R.string.hub_join) { show("join", tasks.first().id) }
            RelatedFiles(projectId = project.id)
        }
    }
}

@Composable
private fun ProjectView.TaskDetails(task: ProjectTask) {
    val parent = state.projects.first { it.id == task.projectId }
    val people = state.team(task.id)
    val board = state.board(task.id)
    val count = board.count { it.kind == PostKind.HANDOFF }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(14.dp, 6.dp)) {
        item {
            ProjectHeader(task.name) { SmallAction(R.string.edit) { show("editTask", task.id) } }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton({ show("project", parent.id) }) { Text(parent.name) }
                ProgressLabel(task.status)
            }
            if (task.description.isNotBlank()) Text(task.description, style = MaterialTheme.typography.bodyMedium)
            if (task.progress.isNotBlank()) Text(task.progress, style = MaterialTheme.typography.bodyMedium)
            ProgressMeter(task.done, task.total)
            if (task.requestedBy != null) Text(stringResource(R.string.hub_review), color = MaterialTheme.colorScheme.tertiary)
            HubRow(Glyphs.Notes, stringResource(R.string.wp_directory),
                stringResource(R.string.wp_counts, board.count { it.kind == PostKind.GUIDE }, count)) { show("board", task.id) }
            ProjectHeader(if (people.isEmpty()) stringResource(R.string.wp_no_chats) else
                stringResource(R.string.wp_members_count, people.count { it.status == ProjectStatus.COMPLETED }, people.size)) {
                SmallAction(R.string.wp_new_chat) { show("createMember", task.id) }
            }
        }
        items(people, key = { it.id }) { member ->
            HubRow(Glyphs.Prompt, member.signature, member.progress.ifBlank { member.duty }, { ProgressLabel(member.status) }) {
                show("member", member.conversationId)
            }
        }
        item {
            val completed = task.status == ProjectStatus.COMPLETED
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                SmallAction(R.string.hub_join) { show("join", task.id) }
                SmallAction(if (completed) R.string.wp_reopen else R.string.wp_accept) { perform { store.accept(task.id, completed) } }
            }
            RelatedFiles(taskId = task.id)
        }
    }
}

@Composable
private fun ProjectView.RelatedFiles(projectId: String? = null, taskId: String? = null) {
    val vault by koinInject<WorkVault>().state.collectAsStateWithLifecycle()
    val entries = vault.related(projectId, taskId)
    val target = if (taskId == null) "project" else "task"
    val route = Screen.Work("vault", target = target, id = taskId ?: projectId)
    ProjectHeader(stringResource(R.string.wp_files)) { SmallAction(R.string.wp_manage) { open(route) } }
    entries.take(6).forEach { entry ->
        HubRow(Glyphs.File, entry.name, vault.path(entry.id)) {
            open(Screen.Work("vault", target = "entry", id = entry.id))
        }
    }
}

@Composable
private fun ProjectView.MemberDetails(member: ProjectMember) {
    val nav = LocalNavController.current
    val repo = koinInject<ConversationRepository>()
    val id = member.conversationId
    val title by produceState("", id) { value = repo.getActiveConversationSummaries(listOf(id))[id]?.title.orEmpty() }
    ProjectForm {
        ProjectHeader(member.signature) { SmallAction(R.string.edit) { show("editMember", id) } }
        HubRow(Glyphs.Prompt, title.ifBlank { member.signature }, stringResource(R.string.wp_open_chat)) {
            nav.navigate(Screen.Chat(id))
        }
        if (member.duty.isNotEmpty()) Text(member.duty)
        if (member.brief.isNotEmpty()) Text(member.brief, style = MaterialTheme.typography.bodyMedium)
        ProgressLabel(member.status)
        if (member.progress.isNotEmpty()) Text(member.progress)
        ProgressMeter(member.done, member.total)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button({ perform { store.start(member) } }) { Text(stringResource(R.string.wp_start)) }
            SmallAction(R.string.wp_move) { show("join", member.taskId, id) }
        }
        HubRow(Glyphs.Work, state.task(member.taskId).name) { show("task", member.taskId) }
        HubRow(Glyphs.Notes, stringResource(R.string.wp_directory)) { show("board", member.taskId) }
        HubRow(Glyphs.Context, stringResource(R.string.hub_context)) { open(Screen.Work("context", id, "local")) }
        HubRow(Glyphs.Companion, stringResource(R.string.hub_runs)) { open(Screen.Work("runs", id, "local")) }
    }
}
