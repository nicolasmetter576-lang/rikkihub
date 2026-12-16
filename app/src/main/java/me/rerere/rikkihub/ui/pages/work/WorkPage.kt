package me.rerere.rikkihub.ui.pages.work

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.runtime.rememberNavBackStack
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.board.WorkStatus
import me.rerere.rikkihub.data.board.WorkTask
import me.rerere.rikkihub.data.board.awaitingApproval
import me.rerere.rikkihub.data.projects.ProjectStatus
import me.rerere.rikkihub.data.projects.ProjectStore
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.vault.WorkVault
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.service.WorkCoordinator
import me.rerere.rikkihub.ui.components.ai.WorkContextPage
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.pages.chat.WorkPanel
import me.rerere.rikkihub.ui.pages.chat.name
import me.rerere.rikkihub.ui.pages.chat.stateLabel
import me.rerere.rikkihub.ui.pages.projects.ProjectPane
import me.rerere.rikkihub.ui.pages.vault.WorkVaultPage
import me.rerere.rikkihub.ui.theme.Glyph
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.ui.theme.TitleGlyph
import me.rerere.rikkihub.utils.chatScreen
import me.rerere.rikkihub.utils.toLocalDateTime
import org.koin.compose.koinInject
import java.time.Instant
import kotlin.uuid.Uuid

private val WorkTask.needsAttention: Boolean
    get() = awaitingApproval || questionId != null && status == WorkStatus.SLEEPING ||
        status == WorkStatus.INTERRUPTED || status == WorkStatus.UNKNOWN

@Composable
private fun hasPending(work: WorkCoordinator): Boolean {
    val projects = koinInject<ProjectStore>()
    val vault = koinInject<WorkVault>()
    val requests by remember(projects) {
        projects.state.map { it.pendingCount > 0 }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(false)
    val transfers by remember(vault) {
        vault.state.map { it.pendingCount > 0 }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(false)
    val active by remember(work) {
        work.ledger.observeActive().map { rows -> rows.any { it.needsAttention } }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(false)
    return requests || transfers || active
}

@Composable
internal fun WorkShortcut() {
    val work = koinInject<ChatService>().work
    Box {
        GlyphIcon(Glyphs.Work, size = 25.dp)
        if (work != null && hasPending(work)) {
            Box(Modifier.align(Alignment.TopEnd).size(7.dp).background(MaterialTheme.colorScheme.error, CircleShape))
        }
    }
}

internal class WorkLeaveGuard {
    var beforeLeave: ((() -> Unit) -> Unit)? by mutableStateOf(null)

    fun leave(action: () -> Unit) {
        val confirm = beforeLeave
        if (confirm == null) action() else confirm(action)
    }
}

internal val LocalWorkLeaveGuard = staticCompositionLocalOf<WorkLeaveGuard> { error("Missing work navigation") }

private val tabs = listOf(
    Triple("home", R.string.hub_overview, Glyphs.AssistantBoard),
    Triple("projects", R.string.hub_projects, Glyphs.Work),
    Triple("vault", R.string.work_documents, Glyphs.File),
    Triple("context", R.string.hub_context, Glyphs.Context),
)

@Composable
internal fun WorkPage(entry: Screen.Work) {
    val nav = LocalNavController.current
    val work = koinInject<ChatService>().work ?: return
    val guard = remember { WorkLeaveGuard() }
    val stack = rememberNavBackStack(entry)
    val holder = rememberSaveableStateHolder()
    val current = stack.last() as Screen.Work
    val context = LocalContext.current
    LaunchedEffect(current) { recordWorkVisit(context, current) }
    val pending = hasPending(work)
    val overrideCount by ContextJournal.overrideCount.collectAsStateWithLifecycle()
    fun trim(size: Int) {
        while (stack.size > size) {
            holder.removeState(stack.lastIndex)
            stack.removeAt(stack.lastIndex)
        }
    }
    fun back() = guard.leave {
        if (stack.size == 1) nav.popBackStack() else trim(stack.lastIndex)
    }
    fun open(route: Screen.Work, origin: Int = stack.lastIndex) = guard.leave {
        val existing = stack.indexOf(route)
        if (existing >= 0) {
            trim(existing + 1)
            return@leave
        }
        val from = stack[origin] as Screen.Work
        trim(origin + 1)
        if (route.tab == "projects" && from.tab == route.tab && from.target == "post" && route.target == "post") {
            holder.removeState(origin)
            stack[origin] = route
        } else {
            stack.add(route)
        }
    }
    BackHandler(stack.size > 1 || guard.beforeLeave != null) { back() }
    val heading = when (current.tab) {
        "search" -> R.string.hub_search
        "organize" -> R.string.hub_organize
        "runs" -> R.string.hub_runs
        "home" -> R.string.work_access
        else -> tabs.first { it.first == current.tab }.second
    }
    Scaffold(
        topBar = {
            AppTopBar(
                title = { Text(stringResource(heading), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { BackButton(onClick = ::back) },
                actions = {
                    if (current.tab != "search") {
                        IconButton({ open(Screen.Work("search")) }, Modifier.testTag("work_search")) {
                            TitleGlyph(Glyphs.Find, stringResource(R.string.hub_search))
                        }
                    }
                    if (current.tab != "organize") {
                        IconButton({ open(Screen.Work("organize")) }, Modifier.testTag("work_organize")) {
                            TitleGlyph(Glyphs.Menu, stringResource(R.string.hub_organize))
                        }
                    }
                },
            )
        },
    ) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding).imePadding()) {
            val wide = maxWidth >= 680.dp
            val count = when {
                maxWidth >= 1100.dp -> 3
                wide -> 2
                else -> 1
            }
            fun switch(key: String) = guard.leave {
                trim(1)
                holder.removeState(0)
                stack[0] = Screen.Work(key, entry.conversationId)
            }
            val tabIcon: @Composable (String, Glyph) -> Unit = { key, glyph ->
                BadgedBox(badge = {
                    if (key == "context" && overrideCount > 0) Badge { Text(overrideCount.toString()) }
                    if (key == "home" && pending && current.tab != key) Badge()
                }) { GlyphIcon(glyph, contentDescription = null, size = 21.dp) }
            }
            Row(Modifier.fillMaxSize()) {
                if (wide) NavigationRail(windowInsets = WindowInsets(0)) {
                    for ((key, label, glyph) in tabs) {
                        NavigationRailItem(
                            selected = current.tab == key,
                            onClick = { switch(key) },
                            icon = { tabIcon(key, glyph) },
                            label = { Text(stringResource(label), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            modifier = Modifier.testTag("work_$key"),
                        )
                    }
                }
                Column(Modifier.weight(1f)) {
                    Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                        val first = (stack.size - count).coerceAtLeast(0)
                        for (index in first..stack.lastIndex) {
                            if (index > first) VerticalDivider()
                            val route = stack[index] as Screen.Work
                            val width = if (first == stack.lastIndex) Modifier.widthIn(max = 880.dp).fillMaxWidth()
                                else Modifier.weight(if (index == stack.lastIndex) 1.16f else 1f)
                            Box(width.fillMaxHeight()) {
                                key(route, index) {
                                    holder.SaveableStateProvider(index) {
                                        CompositionLocalProvider(LocalWorkLeaveGuard provides guard) {
                                            WorkContent(work, route, current, { open(it, index) }, ::back)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (!wide) {
                        NavigationBar(windowInsets = WindowInsets(0), tonalElevation = 0.dp) {
                            for ((key, label, glyph) in tabs) {
                                val selected = current.tab == key
                                NavigationBarItem(
                                    selected = selected,
                                    onClick = { switch(key) },
                                    icon = { tabIcon(key, glyph) },
                                    label = { Text(stringResource(label), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                    modifier = Modifier.testTag("work_$key"),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WorkContent(work: WorkCoordinator, route: Screen.Work, current: Screen.Work, open: (Screen.Work) -> Unit, back: () -> Unit) {
    val nav = LocalNavController.current
    when (route.tab) {
        "projects" -> ProjectPane(route, open, back, current)
        "vault" -> WorkVaultPage(route, open, back)
        "context" -> WorkContextPage(
            modifier = Modifier.fillMaxSize(),
            conversationId = if (route.target == null) null else route.conversationId?.let(Uuid::parseOrNull),
            anchor = route.id,
            runId = route.extra,
            query = route.query,
            open = open,
            back = back,
            focused = route == current,
            onOpenChat = { id, node -> nav.navigate(chatScreen(id, nodeId = node)) },
        )
        "runs" -> {
            val task by produceState<WorkTask?>(null, route.id) {
                route.id?.let { value = work.ledger.get(it) }
            }
            if (route.id == null || task != null) {
                WorkPanel(
                    work, route.conversationId.orEmpty(), global = route.target != "local",
                    initialTab = if (route.target == "documents") 2 else 0,
                    initialTask = task, onInspect = null, onDismiss = back,
                )
            } else TextButton(onClick = back) { Text(stringResource(R.string.work_empty)) }
        }
        "search", "organize" -> WorkCatalog(route, open)
        else -> WorkOverview(work, route.conversationId, open)
    }
}

@Composable
private fun WorkOverview(work: WorkCoordinator, conversation: String?, open: (Screen.Work) -> Unit) {
    val projects by koinInject<ProjectStore>().state.collectAsStateWithLifecycle()
    val vault by koinInject<WorkVault>().state.collectAsStateWithLifecycle()
    val tasks by remember(work) { work.ledger.observeActive() }.collectAsStateWithLifecycle(emptyList())
    val repo = koinInject<ConversationRepository>()
    val names by produceState(emptyMap<String, String>(), tasks.map { it.conversationId }.distinct()) {
        value = repo.getActiveConversationSummaries(tasks.map { it.conversationId }).mapValues { it.value.title }
    }
    val member = conversation?.let(projects::member)
    val owner = projects.tasks.find { it.id == member?.taskId }
    val pendingPosts = projects.posts.filter { post ->
        post.active && post.mentions.any { it.needsApproval }
    }
    val review = projects.tasks.filter { it.status == ProjectStatus.REVIEW || it.requestedBy != null }
    val blocked = projects.tasks.filter { !it.archived && it.status == ProjectStatus.BLOCKED }
    val active = projects.tasks.filter { !it.archived && it.status == ProjectStatus.ACTIVE }
    val transfers = remember(vault) { vault.entries.filter { e -> vault.visible(e) && e.links.any { it.pending } } }
    val recent = remember(vault) {
        vault.entries.filter { !it.archived && !it.folder && vault.visible(it) }.sortedByDescending { it.modifiedAt }.take(6)
    }
    val (attention, running) = tasks.partition { it.needsAttention }
    fun taskLink(id: String) = Screen.Work("projects", target = "task", id = id)
    fun fileLink(id: String) = Screen.Work("vault", target = "entry", id = id)
    @Composable fun execution(task: WorkTask) {
        HubRow(Glyphs.Companion, names[task.conversationId].orEmpty().ifBlank { task.name() },
            task.name() + " · " + task.stateLabel(tasks)) {
            open(Screen.Work("runs", task.conversationId, id = task.id))
        }
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize().testTag("work_overview_list"),
        contentPadding = PaddingValues(start = 16.dp, top = 6.dp, end = 16.dp, bottom = 20.dp),
    ) {
        if (pendingPosts.isNotEmpty() || review.isNotEmpty() || transfers.isNotEmpty() || attention.isNotEmpty()) {
            item { HubHeading(R.string.hub_attention) }
            items(pendingPosts, key = { it.id }) { post ->
                val targets = post.mentions.filter { it.needsApproval }.joinToString { "@${it.signature}" }
                HubRow(Glyphs.Prompt, post.title, stringResource(R.string.hub_wake, targets)) {
                    open(Screen.Work("projects", target = "post", id = post.id))
                }
            }
            items(review) { task ->
                HubRow(Glyphs.Work, task.name, stringResource(R.string.hub_review)) { open(taskLink(task.id)) }
            }
            items(transfers) { file ->
                HubRow(Glyphs.File, file.name, stringResource(R.string.hub_transfer)) { open(fileLink(file.id)) }
            }
            items(attention) { execution(it) }
        }
        if (projects.projects.isEmpty()) item {
            HubRow(Glyphs.AssistantBoard, stringResource(R.string.wp_new_project), stringResource(R.string.hub_start)) {
                open(Screen.Work("projects", target = "newProject"))
            }
        }
        if (conversation != null) {
            item {
                HubHeading(R.string.work_local)
                if (owner != null) {
                    HubRow(Glyphs.Work, owner.name, member?.signature.orEmpty()) { open(taskLink(owner.id)) }
                } else {
                    HubRow(Glyphs.Work, stringResource(R.string.hub_join)) {
                        open(Screen.Work("projects", target = "join", extra = conversation))
                    }
                }
                HubRow(Glyphs.Context, stringResource(R.string.chat_page_context_records)) {
                    open(Screen.Work("context", conversation, "local"))
                }
            }
        }
        if (blocked.isNotEmpty()) {
            item { HubHeading(R.string.hub_blocked) }
            items(blocked) { task -> HubRow(Glyphs.Work, task.name, task.progress) { open(taskLink(task.id)) } }
        }
        if (active.isNotEmpty() || running.isNotEmpty()) {
            item { HubHeading(R.string.hub_running) }
            items(active) { task -> HubRow(Glyphs.Work, task.name, task.progress) { open(taskLink(task.id)) } }
            items(running) { execution(it) }
        }
        if (recent.isNotEmpty()) {
            item { HubHeading(R.string.hub_recent) }
            items(recent) { file ->
                HubRow(Glyphs.File, file.name, Instant.ofEpochMilli(file.modifiedAt).toLocalDateTime()) {
                    open(fileLink(file.id))
                }
            }
        }
        item {
            HubHeading(R.string.hub_more)
            HubRow(Glyphs.AssistantBoard, stringResource(R.string.hub_runs), stringResource(R.string.work_model)) {
                open(Screen.Work("runs", conversation))
            }
            HubRow(Glyphs.DrawerNotes, stringResource(R.string.hub_originals)) {
                open(Screen.Work("runs", conversation, "documents"))
            }
            HubRow(Glyphs.Menu, stringResource(R.string.hub_organize)) { open(Screen.Work("organize")) }
        }
    }
}

@Composable
internal fun HubHeading(label: Int) {
    Text(
        stringResource(label),
        Modifier.padding(top = 14.dp, bottom = 5.dp),
        style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
    )
}

@Composable
internal fun HubRow(
    icon: Glyph,
    title: String,
    subtitle: String = "",
    trailing: @Composable () -> Unit = {},
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).clickable(onClick = onClick)
            .heightIn(min = 46.dp).padding(horizontal = 4.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        GlyphIcon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, size = 20.dp)
        Column(Modifier.weight(1f)) {
            Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
            if (subtitle.isNotBlank()) {
                Text(subtitle, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        trailing()
    }
}
