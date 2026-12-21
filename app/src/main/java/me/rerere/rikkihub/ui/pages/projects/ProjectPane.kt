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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.projects.*
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.vault.WorkVault
import me.rerere.rikkihub.data.vault.LinkStatus
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.pages.work.WorkHeading
import me.rerere.rikkihub.ui.pages.work.WorkOrganize
import me.rerere.rikkihub.ui.pages.work.LocalWorkLeaveGuard
import me.rerere.rikkihub.ui.pages.work.LocalWorkActive
import me.rerere.rikkihub.ui.pages.work.LocalWorkWide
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
    val undoEnd: (ProjectHistory) -> Unit,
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
    val feedback = remember { SnackbarHostState() }
    fun perform(action: suspend () -> Unit) {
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
    val page = ProjectView(route, current, store, state, open, onBack, { h ->
        scope.launch {
            feedback.currentSnackbarData?.dismiss()
            val result = feedback.showSnackbar(
                context.getString(R.string.wp_ended), context.getString(R.string.history_page_undo),
                duration = SnackbarDuration.Short,
            )
            if (result == SnackbarResult.ActionPerformed) perform {
                store.restore(h, h.post.revision + 1)
                Toast.makeText(context, R.string.wp_restored, Toast.LENGTH_SHORT).show()
            }
        }
    }, ::perform)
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
    Box(Modifier.fillMaxSize()) {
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
            "post" -> when {
                post == null -> Missing()
                LocalWorkWide.current && post.active -> PostPage(post)
                else -> TaskBoard(state.task(post.taskId), post.id)
            }
            "history" -> if (task != null) BoardHistory(task) else Missing()
            "write" -> if (task != null) PostForm(task, null) else Missing()
            "editPost" -> if (post != null) PostForm(state.task(post.taskId), post) else Missing()
            "settings" -> if (task != null) RulesForm(task) else Missing()
            else -> Missing()
        }
      }
      SnackbarHost(feedback, Modifier.align(Alignment.BottomCenter))
    }
}

@Composable
private fun Missing() {
    Text(stringResource(R.string.wp_unavailable), Modifier.padding(16.dp))
}

@Composable
internal fun ProjectView.FormBack(dirty: Boolean): () -> Unit {
    val guard = LocalWorkLeaveGuard.current
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    val intercept: (() -> Unit) -> Unit = remember { { proceed -> pending = proceed } }
    if (LocalWorkActive.current && dirty) {
        DisposableEffect(guard) {
            guard.beforeLeave = intercept
            onDispose { if (guard.beforeLeave === intercept) guard.beforeLeave = null }
        }
    }
    pending?.let { proceed ->
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text(stringResource(R.string.work_unsaved)) },
            confirmButton = { SmallAction(R.string.workspace_editor_discard) { pending = null; proceed() } },
            dismissButton = { SmallAction(R.string.cancel) { pending = null } },
        )
    }
    return {
        if (guard.beforeLeave === intercept) guard.beforeLeave = null
        back()
    }
}

@Composable
internal fun ProjectMenu(vararg choices: Pair<Int, () -> Unit>?, creating: Boolean = false) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton({ expanded = true }) {
            GlyphIcon(if (creating) Glyphs.More else Glyphs.Actions, stringResource(R.string.more_options))
        }
        DropdownMenu(expanded, { expanded = false }) {
            choices.filterNotNull().forEach { (label, action) ->
                DropdownMenuItem(text = { Text(stringResource(label)) }, onClick = {
                    expanded = false
                    action()
                })
            }
        }
    }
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
        Text(options.find { it.first == selected }?.second ?: stringResource(R.string.wp_select), Modifier.weight(1f),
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
    val titles = listOf(R.string.wp_by_project, R.string.wp_all_tasks, R.string.hub_archive)
    WorkHeading(stringResource(R.string.hub_projects)) {
        ProjectMenu(
            R.string.wp_new_project to { show("newProject") },
            R.string.wp_new_task to { show("newTask") },
            R.string.hub_join to { show("join") },
            creating = true,
        )
    }
    val projects = state.projects.filter { it.archived == (tab == 2) }
        .sortedWith(compareByDescending<WorkProject> { it.pinned }.thenByDescending { it.updatedAt })
    val tasks = state.tasks.filter { it.archived == (tab == 2) }
        .sortedWith(compareByDescending<ProjectTask> { it.pinned }.thenByDescending { it.updatedAt })
    LazyColumn(Modifier.fillMaxSize().testTag("work_projects"), contentPadding = PaddingValues(14.dp, 6.dp)) {
        item {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                titles.forEachIndexed { i, text -> FilterChip(tab == i, { tab = i }, { Text(stringResource(text)) }) }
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
            if (tab == 2) Text(stringResource(R.string.wp_empty_history))
            else SmallAction(R.string.wp_new_project) { show("newProject") }
        }
    }
}

@Composable
private fun ProjectView.ProjectDetails(project: WorkProject) {
    val tasks = state.tasks.filter { it.projectId == project.id }
    WorkHeading(project.name) {
        WorkOrganize(route) { organize ->
            ProjectMenu(R.string.wp_edit_project to { show("editProject", project.id) }, R.string.hub_organize to organize)
        }
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(14.dp, 6.dp)) {
        item {
            if (project.description.isNotBlank()) Text(project.description)
            HubRow(Glyphs.Notes, stringResource(R.string.wp_project_directory), stringResource(R.string.wp_structure)) { show("books", project.id) }
            ProjectHeader(if (tasks.isEmpty()) stringResource(R.string.wp_no_tasks) else
                stringResource(R.string.wp_tasks_count, tasks.count { it.status == ProjectStatus.COMPLETED }, tasks.size)) {
                SmallAction(R.string.wp_new_task) { show("newTask", project.id) }
            }
        }
        items(tasks, key = { it.id }) { TaskLink(it) }
        item {
            SmallAction(R.string.wp_add_existing) { show("join", project.id) }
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
    val new = board.count(state::unread)
    val reviewing = task.status == ProjectStatus.REVIEW || task.requestedBy != null
    val completed = task.status == ProjectStatus.COMPLETED
    val done = people.count { it.status == ProjectStatus.COMPLETED }
    var changing by remember { mutableStateOf(false) }
    var progress by rememberSaveable { mutableStateOf<String?>(null) }
    WorkHeading(task.name, parent.name) {
        WorkOrganize(route) { organize ->
            ProjectMenu(
                R.string.wp_edit_task to { show("editTask", task.id) },
                R.string.wp_project to { show("project", parent.id) },
                if (reviewing) null else (if (completed) R.string.wp_reopen else R.string.wp_accept) to {
                    perform { store.accept(task.id, completed) }
                },
                R.string.wp_rules to { show("settings", task.id) },
                R.string.hub_organize to organize,
            )
        }
    }
    progress?.let { draft ->
        AlertDialog(
            onDismissRequest = { progress = null },
            text = { ProjectField(R.string.wp_progress, draft, 2) { progress = it } },
            confirmButton = { SmallAction(R.string.wp_save) {
                perform { store.saveProgress(task.id, draft.trim()); progress = null }
            } },
            dismissButton = { SmallAction(R.string.cancel) { progress = null } },
        )
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(14.dp, 6.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box {
                    if (completed) ProgressLabel(task.status) else {
                        Row(
                            Modifier.clip(MaterialTheme.shapes.small).clickable { changing = true }.padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            ProgressLabel(task.status)
                            GlyphIcon(Glyphs.Expand, stringResource(R.string.hub_status), size = 16.dp)
                        }
                        DropdownMenu(changing, { changing = false }) {
                            ProjectStatus.entries.filterNot { it == ProjectStatus.COMPLETED }.forEach { status ->
                                DropdownMenuItem(text = { Text(status.label()) }, onClick = {
                                    changing = false
                                    perform { store.setStatus(task.id, status) }
                                })
                            }
                        }
                    }
                }
                TextButton({ progress = task.progress }, modifier = Modifier.weight(1f)) {
                    Text(task.progress.ifBlank { stringResource(R.string.wp_progress) }, Modifier.weight(1f, fill = false))
                    GlyphIcon(Glyphs.Manage, stringResource(R.string.edit), size = 15.dp)
                }
            }
            if (task.description.isNotBlank()) Text(task.description, style = MaterialTheme.typography.bodyMedium)
            if (task.done != null && task.total != null && task.progress.isBlank()) ProgressMeter(task.done, task.total)
            if (reviewing) {
                val requester = people.find { it.id == task.requestedBy }
                val reason = when {
                    requester != null -> stringResource(R.string.wp_requested, requester.signature)
                    people.isNotEmpty() && done == people.size -> stringResource(R.string.wp_all_done, done)
                    else -> stringResource(R.string.hub_review)
                }
                Text(reason, color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.bodyMedium)
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    SmallAction(R.string.wp_defer) { perform { store.deferReview(task) } }
                    Button({ perform { store.accept(task.id, false) } }, shape = MaterialTheme.shapes.small) {
                        Text(stringResource(R.string.wp_accept))
                    }
                }
            }
            HubRow(Glyphs.Notes, stringResource(R.string.wp_directory), when {
                new > 0 -> stringResource(R.string.wp_updates, new)
                board.isEmpty() -> ""
                else -> stringResource(R.string.wp_counts, board.count { it.kind == PostKind.GUIDE }, count)
            }) { show("board", task.id) }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(
                    if (people.isEmpty()) stringResource(R.string.hub_chats)
                    else stringResource(R.string.wp_members_count, done, people.size),
                    Modifier.padding(vertical = 13.dp), style = MaterialTheme.typography.labelLarge,
                )
                SmallAction(R.string.wp_new_chat) { show("createMember", task.id) }
                SmallAction(R.string.wp_add_existing) { show("join", task.id) }
            }
        }
        items(people, key = { it.id }) { member ->
            val tool = awaitingTool(member)
            val nav = LocalNavController.current
            val mentions = board.filter { post -> post.mentions.any { it.memberId == member.id && it.needsApproval } }
            HubRow(
                Glyphs.Prompt, member.signature,
                if (tool) stringResource(R.string.wp_busy) else member.progress.ifBlank { member.duty },
                trailing = {
                    when {
                        tool -> SmallAction(R.string.wp_handle) { nav.navigate(Screen.Chat(member.conversationId)) }
                        mentions.size == 1 -> SmallAction(R.string.wp_needs_approval) { show("post", mentions.single().id) }
                        mentions.isNotEmpty() -> Text(stringResource(R.string.wp_needs_approval))
                        else -> ProgressLabel(member.status)
                    }
                },
            ) { show("member", member.conversationId) }
        }
        item { RelatedFiles(taskId = task.id) }
    }
}

@Composable
internal fun ProjectView.awaitingTool(member: ProjectMember): Boolean {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val chat = koinInject<ChatService>()
    val pending by produceState(false, member.id, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            chat.getGenerationJobStateFlow(Uuid.parse(member.conversationId)).collect {
                value = store.awaitingTool(member)
            }
        }
    }
    return pending
}

@Composable
private fun ProjectView.RelatedFiles(projectId: String? = null, taskId: String? = null) {
    val vault by koinInject<WorkVault>().state.collectAsStateWithLifecycle()
    val entries = vault.related(projectId, taskId).sortedByDescending { it.attentionLinks.isNotEmpty() }
    val target = if (taskId == null) "project" else "task"
    val route = Screen.Work("vault", target = target, id = taskId ?: projectId)
    ProjectHeader(stringResource(R.string.wp_files)) { SmallAction(R.string.wp_manage) { open(route) } }
    entries.take(6).forEach { entry ->
        val link = entry.attentionLinks.singleOrNull()
        val compare = link?.status == LinkStatus.CONFLICT && link.incoming != null
        HubRow(if (entry.folder) Glyphs.File else Glyphs.Document, entry.name, vault.path(entry.id), trailing = {
            if (entry.attentionLinks.isNotEmpty()) Text(
                stringResource(if (compare) R.string.wp_compare else R.string.wp_handle),
                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.tertiary,
            )
        }) {
            when {
                compare -> open(Screen.Work("vault", target = "conflict", id = entry.id, extra = link.id))
                entry.attentionLinks.isNotEmpty() -> open(Screen.Work("vault", target = "connections", id = entry.id))
                else -> open(Screen.Work("vault", target = "entry", id = entry.id))
            }
        }
    }
}

@Composable
private fun ProjectView.MemberDetails(member: ProjectMember) {
    val nav = LocalNavController.current
    val repo = koinInject<ConversationRepository>()
    val id = member.conversationId
    val context = LocalContext.current
    val task = state.task(member.taskId)
    val title by produceState("", id) { value = repo.getActiveConversationSummaries(listOf(id))[id]?.title.orEmpty() }
    val message = store.initialText(member.brief, member.duty)
    val tool = awaitingTool(member)
    var resend by rememberSaveable { mutableStateOf(false) }
    var leave by rememberSaveable { mutableStateOf(false) }
    fun start() = perform {
        val result = store.start(member)
        Toast.makeText(context, if (result == DeliveryState.AWAKE) R.string.wp_awake else R.string.wp_queued, Toast.LENGTH_SHORT).show()
    }
    WorkHeading(member.signature, task.name) {
        ProjectMenu(
            R.string.edit to { show("editMember", id) },
            if (member.initialSent) R.string.wp_resend to { resend = true } else null,
            R.string.wp_move to { show("join", extra = id) },
            R.string.wp_leave to { leave = true },
        )
    }
    if (resend) AlertDialog(
        onDismissRequest = { resend = false }, title = { Text(stringResource(R.string.wp_resend)) },
        text = { Text(message, Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = { SmallAction(R.string.wp_resend) { resend = false; start() } },
        dismissButton = { SmallAction(R.string.cancel) { resend = false } },
    )
    if (leave) AlertDialog(
        onDismissRequest = { leave = false }, title = { Text(stringResource(R.string.wp_leave)) },
        text = { Text(stringResource(R.string.wp_move_notice)) },
        confirmButton = { SmallAction(R.string.wp_leave) {
            leave = false
            perform {
                store.assign(null, mapOf(id to member.signature), mapOf(id to member.id),
                    mapOf(id to (member.generation to checkNotNull(member.chatCreatedAt))))
                back()
            }
        } },
        dismissButton = { SmallAction(R.string.cancel) { leave = false } },
    )
    ProjectForm {
        HubRow(Glyphs.Prompt, title.ifBlank { member.signature }, stringResource(R.string.wp_open_chat)) {
            nav.navigate(Screen.Chat(id))
        }
        if (member.duty.isNotEmpty()) Text(member.duty)
        ProgressLabel(member.status)
        if (member.progress.isNotEmpty()) Text(member.progress)
        ProgressMeter(member.done, member.total)
        if (tool) HubRow(Glyphs.AssistantTools, stringResource(R.string.wp_busy), stringResource(R.string.wp_handle)) {
            nav.navigate(Screen.Chat(id))
        }
        state.board(task.id).filter { p -> p.mentions.any { it.memberId == member.id && it.needsApproval } }.forEach { post ->
            HubRow(Glyphs.Notes, post.title, stringResource(R.string.wp_needs_approval)) { show("post", post.id) }
        }
        if (!member.initialSent) {
            Text(stringResource(R.string.wp_brief), style = MaterialTheme.typography.labelMedium)
            Text(message, style = MaterialTheme.typography.bodyMedium)
            Button(onClick = ::start, enabled = !tool) { Text(stringResource(R.string.wp_start)) }
        } else if (member.brief.isNotBlank()) Text(member.brief, style = MaterialTheme.typography.bodyMedium)
        HubRow(Glyphs.Work, task.name) { show("task", task.id) }
        HubRow(Glyphs.Notes, stringResource(R.string.wp_directory)) { show("board", task.id) }
        HubRow(Glyphs.File, stringResource(R.string.vault_legacy)) { open(Screen.Work("vault", id, "local")) }
        HubRow(Glyphs.Companion, stringResource(R.string.hub_runs)) { open(Screen.Work("runs", id, "local")) }
        HubRow(Glyphs.Context, stringResource(R.string.wp_actual)) { open(Screen.Work("context", id, "local")) }
        HubRow(Glyphs.AssistantTools, stringResource(R.string.wp_readable, member.signature)) {
            show("read", task.id, member.id)
        }
    }
}
