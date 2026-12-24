package me.rerere.rikkihub.ui.pages.work

import android.content.Context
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
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.projects.DeliveryState
import me.rerere.rikkihub.data.vault.LinkStatus
import me.rerere.rikkihub.data.vault.VaultEntry
import me.rerere.rikkihub.ui.pages.vault.statusLabel
import me.rerere.rikkihub.utils.JsonInstant
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.combine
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

internal fun Context.workChatTitle(title: String, createdAt: Instant): String =
    title.ifBlank { getString(R.string.favorite_page_untitled_conversation) + " · " + createdAt.toLocalDateTime() }

private val WorkTask.needsAttention: Boolean
    get() = awaitingApproval || error == "WAITING_TOOL" || questionId != null ||
        status == WorkStatus.INTERRUPTED || status == WorkStatus.UNKNOWN

@Composable
private fun hasPending(work: WorkCoordinator): Boolean {
    val projects = koinInject<ProjectStore>()
    val vault = koinInject<WorkVault>()
    val requests by remember(projects) {
        projects.state.map { it.pendingCount > 0 }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(false)
    val transfers by remember(vault) {
        vault.state.map { it.attentionCount > 0 }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(false)
    val active by remember(work) {
        combine(work.ledger.observeActive(), work.ledger.observeDeferred()) { rows, deferred ->
            rows.any { it.needsAttention && it.id !in deferred }
        }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(false)
    return requests || transfers || active
}

@Composable
internal fun WorkShortcut() {
    val work = koinInject<ChatService>().work
    Box {
        GlyphIcon(Glyphs.Work, size = 25.dp)
        if (work != null && hasPending(work)) {
            val label = stringResource(R.string.hub_attention)
            Box(Modifier.align(Alignment.TopEnd).size(7.dp).background(MaterialTheme.colorScheme.error, CircleShape)
                .semantics { contentDescription = label })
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

internal val LocalWorkWide = compositionLocalOf { false }
internal val LocalWorkActive = compositionLocalOf { true }

private data class Heading(
    val title: String,
    val subtitle: String?,
    val back: (() -> Unit)?,
    val onSearch: (() -> Unit)?,
    val search: Boolean,
    val actions: @Composable RowScope.() -> Unit,
)

private class WorkBar {
    var heading by mutableStateOf<State<Heading>?>(null)
}

private val LocalWorkBar = staticCompositionLocalOf<WorkBar?> { null }

@Composable
internal fun WorkHeading(
    title: String,
    subtitle: String? = null,
    onBack: (() -> Unit)? = null,
    onSearch: (() -> Unit)? = null,
    search: Boolean = true,
    actions: @Composable RowScope.() -> Unit = {},
) {
    val bar = LocalWorkBar.current ?: return
    val latest = rememberUpdatedState(Heading(title, subtitle, onBack, onSearch, search, actions))
    DisposableEffect(bar) {
        bar.heading = latest
        onDispose { if (bar.heading === latest) bar.heading = null }
    }
}

private val tabs = listOf(
    Triple("home", R.string.hub_overview, Glyphs.AssistantBoard),
    Triple("projects", R.string.hub_projects, Glyphs.Work),
    Triple("vault", R.string.work_documents, Glyphs.File),
    Triple("context", R.string.hub_context, Glyphs.Context),
)

private fun Screen.Work.section(origin: String) = when (tab) {
    "projects", "vault", "context" -> tab
    "search", "organize" -> origin
    "runs" -> if (target == "documents") "vault" else "home"
    else -> "home"
}

@Serializable
private data class WorkLocation(val page: Screen.Work, val key: Int, val from: String? = null)

@Serializable
private data class WorkHistory(
    val tab: String,
    val paths: Map<String, List<WorkLocation>>,
    val nextKey: Int,
) {
    val stack get() = paths.getValue(tab)

    companion object {
        val saver = Saver<WorkHistory, String>(
            save = { JsonInstant.encodeToString(serializer(), it) },
            restore = { JsonInstant.decodeFromString(serializer(), it) },
        )
    }
}

@Composable
private fun WorkTitle(text: String, subtitle: String?) {
    var truncated by remember(text) { mutableStateOf(false) }
    var showTitle by remember { mutableStateOf(false) }
    Column(if (truncated) Modifier.clickable { showTitle = true } else Modifier) {
        Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis, onTextLayout = { truncated = it.hasVisualOverflow })
        if (!subtitle.isNullOrBlank()) Text(
            subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium,
        )
    }
    if (showTitle) AlertDialog(
        onDismissRequest = { showTitle = false },
        text = { Text(listOfNotNull(text, subtitle).joinToString("\n")) },
        confirmButton = { TextButton(onClick = { showTitle = false }) { Text(stringResource(R.string.common_confirm)) } },
    )
}

@Composable
internal fun WorkPage(entry: Screen.Work) {
    val nav = LocalNavController.current
    val work = koinInject<ChatService>().work ?: return
    val guard = remember { WorkLeaveGuard() }
    val holder = rememberSaveableStateHolder()
    fun root(tab: String) = Screen.Work(tab, entry.conversationId)
    var history by rememberSaveable(entry, stateSaver = WorkHistory.saver) {
        val selected = entry.section("home")
        val paths = tabs.mapIndexed { i, (tab) ->
            tab to listOf(WorkLocation(if (tab == selected) entry else root(tab), i))
        }.toMap()
        mutableStateOf(WorkHistory(selected, paths, tabs.size))
    }
    val stack = history.stack
    val current = stack.last()
    val bar = remember(current.key) { WorkBar() }
    val context = LocalContext.current
    LaunchedEffect(current.key) { recordWorkVisit(context, current.page) }
    val pending = hasPending(work)
    val overrideCount by ContextJournal.overrideCount.collectAsStateWithLifecycle()

    fun update(tab: String, paths: Map<String, List<WorkLocation>>) {
        for ((key, path) in history.paths) {
            val next = paths.getValue(key)
            for (old in path) if (next.none { it.key == old.key }) holder.removeState(old.key)
        }
        history = WorkHistory(tab, paths, history.nextKey + 1)
    }
    fun back() = guard.leave {
        val path = history.stack
        if (path.size == 1) nav.popBackStack()
        else update(path.last().from ?: history.tab, history.paths + (history.tab to path.dropLast(1)))
    }
    fun navigateBack() {
        val inner = bar.heading?.value?.back
        if (inner != null) inner() else back()
    }
    fun switch(key: String) = guard.leave {
        val paths = history.paths.mapValues { (tab, path) ->
            if (key == history.tab && tab == key) {
                val base = root(tab)
                listOf(path.first().takeIf { it.page == base } ?: WorkLocation(base, history.nextKey))
            } else path.map { if (it.from == null) it else it.copy(from = null) }
        }
        update(key, paths)
    }
    fun open(route: Screen.Work, origin: WorkLocation) = guard.leave {
        val source = history.tab
        val end = history.stack.indexOfFirst { it.key == origin.key }
        if (end < 0) return@leave
        val path = history.stack.take(end + 1)
        val target = route.section(source)
        val paths = history.paths.toMutableMap()
        paths[source] = path
        val next = WorkLocation(route, history.nextKey)
        val boundary = path.indexOfLast { it.from != null || it.page.tab in listOf("search", "organize") }
        val existing = path.indexOfLast { it.page == route }
        paths[target] = when {
            target != source -> paths.getValue(target) + next.copy(from = source)
            existing >= 0 && existing >= boundary -> path.take(existing + 1)
            route.tab == "projects" && route.target == "post" && origin.page.target == "post" ->
                path.dropLast(1) + next.copy(from = origin.from)
            else -> path + next
        }
        update(target, paths)
    }
    BackHandler { navigateBack() }
    val heading = when (current.page.tab) {
        "search", "organize" -> R.string.hub_search
        "runs" -> if (current.page.target == "documents") R.string.work_documents else R.string.hub_runs
        "home" -> R.string.work_access
        else -> tabs.first { it.first == history.tab }.second
    }
    Scaffold(
        topBar = {
            val info = bar.heading?.value
            AppTopBar(
                title = { WorkTitle(info?.title ?: stringResource(heading), info?.subtitle) },
                navigationIcon = { BackButton(onClick = ::navigateBack) },
                actions = {
                    if (info?.search != false && current.page.tab !in listOf("search", "organize", "runs")) {
                        IconButton(onClick = info?.onSearch ?: {
                            open(Screen.Work("search", target = history.tab), current)
                        }, modifier = Modifier.testTag("work_search")) {
                            TitleGlyph(Glyphs.Find, stringResource(R.string.hub_search))
                        }
                    }
                    info?.actions?.invoke(this)
                },
            )
        },
    ) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding).imePadding()) {
            val wide = maxWidth >= 680.dp
            val count = when {
                current.page.tab in listOf("search", "organize") -> 1
                maxWidth >= 1100.dp -> 3
                wide -> 2
                else -> 1
            }
            val tabIcon: @Composable (String, Glyph) -> Unit = { key, glyph ->
                BadgedBox(badge = {
                    if (key == "context" && overrideCount > 0) Badge { Text(overrideCount.toString()) }
                    if (key == "home" && pending && history.tab != key) Badge(Modifier.semantics { contentDescription = context.getString(R.string.hub_attention) })
                }) { GlyphIcon(glyph, contentDescription = null, size = 21.dp) }
            }
            Row(Modifier.fillMaxSize()) {
                if (wide) NavigationRail(windowInsets = WindowInsets(0)) {
                    for ((key, label, glyph) in tabs) {
                        NavigationRailItem(
                            selected = history.tab == key,
                            onClick = { switch(key) },
                            icon = { tabIcon(key, glyph) },
                            label = { Text(stringResource(label), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            modifier = Modifier.testTag("work_$key"),
                        )
                    }
                }
                Column(Modifier.weight(1f)) {
                    Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                        val first = maxOf(0, stack.size - count, stack.indexOfLast { it.page.tab in listOf("search", "organize") } + 1)
                            .coerceAtMost(stack.lastIndex)
                        for (index in first..stack.lastIndex) {
                            if (index > first) VerticalDivider()
                            val item = stack[index]
                            val active = item.key == current.key
                            val width = if (first == stack.lastIndex) Modifier.widthIn(max = 880.dp).fillMaxWidth()
                                else Modifier.weight(if (active) 1.16f else 1f)
                            key(item.key) {
                                val local = if (active) bar else remember { WorkBar() }
                                Column(width.fillMaxHeight()) {
                                    if (!active) {
                                        val info = local.heading?.value
                                        if (info != null) Row(
                                            Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp).heightIn(min = 44.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Box(Modifier.weight(1f)) { WorkTitle(info.title, info.subtitle) }
                                            info.actions(this)
                                        }
                                    }
                                    holder.SaveableStateProvider(item.key) {
                                        CompositionLocalProvider(
                                            LocalWorkLeaveGuard provides guard, LocalWorkWide provides wide,
                                            LocalWorkActive provides active, LocalWorkBar provides local,
                                        ) {
                                            WorkContent(work, item.page, current.page, { open(it, item) }, ::back)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (!wide) NavigationBar(windowInsets = WindowInsets(0), tonalElevation = 0.dp) {
                        for ((key, label, glyph) in tabs) {
                            NavigationBarItem(
                                selected = history.tab == key,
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


@Composable
private fun WorkContent(work: WorkCoordinator, route: Screen.Work, current: Screen.Work, open: (Screen.Work) -> Unit, back: () -> Unit) {
    val nav = LocalNavController.current
    if (route.tab == "runs" && route.target == "documents") {
        WorkVaultPage(Screen.Work("vault", route.conversationId, if (route.conversationId == null) "documents" else "local"), open, back)
        return
    }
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
                    openDocuments = { id -> open(Screen.Work("vault", id, if (id == null) "documents" else "local")) },
                    onOpenOriginal = { chat, node, _ -> nav.navigate(chatScreen(chat, nodeId = node)) },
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
    val nav = LocalNavController.current
    val member = conversation?.let(projects::member)
    val owner = projects.tasks.find { it.id == member?.taskId }
    val pendingPosts = projects.posts.filter { post ->
        post.active && post.mentions.any { it.needsApproval }
    }
    val review = projects.tasks.filter { it.status == ProjectStatus.REVIEW || it.requestedBy != null }
    val blocked = projects.tasks.filter { !it.archived && it.status == ProjectStatus.BLOCKED }
    val active = projects.tasks.filter { !it.archived && it.status == ProjectStatus.ACTIVE && it.requestedBy == null }
    val transfers = remember(vault) { vault.entries.filter { e -> vault.visible(e) && e.attentionLinks.isNotEmpty() } }
    val recent = remember(vault) {
        vault.entries.filter { !it.archived && !it.folder && vault.visible(it) }.sortedByDescending { it.modifiedAt }.take(6)
    }
    val repeatedNames = remember(vault) {
        vault.entries.filter { vault.visible(it) }.groupingBy { it.name }.eachCount().filterValues { it > 1 }.keys
    }
    fun fileDetail(file: VaultEntry, detail: String): String =
        if (file.name !in repeatedNames || file.parentId == null) detail
        else vault.path(file.parentId) + " · " + detail
    val (attention, running) = tasks.partition { it.needsAttention }
    fun taskLink(id: String) = Screen.Work("projects", target = "task", id = id)
    fun fileLink(id: String) = Screen.Work("vault", target = "entry", id = id)
    @Composable fun execution(task: WorkTask) {
        HubRow(Glyphs.Companion, names[task.conversationId].orEmpty().ifBlank { task.name() },
            task.name() + " · " + task.stateLabel(tasks)) {
            if (task.awaitingApproval) {
                nav.navigate(Screen.Chat(task.conversationId))
            } else open(Screen.Work("runs", task.conversationId, id = task.id))
        }
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize().testTag("work_overview_list"),
        contentPadding = PaddingValues(start = 16.dp, top = 6.dp, end = 16.dp, bottom = 20.dp),
    ) {
        if (pendingPosts.isNotEmpty() || review.isNotEmpty() || transfers.isNotEmpty() || attention.isNotEmpty()) {
            item { HubHeading(R.string.hub_attention) }
            items(pendingPosts, key = { it.id }) { post ->
                val targets = post.mentions.filter { it.needsApproval }.map {
                    val who = projects.members.find { m -> m.id == it.memberId }?.signature ?: it.signature
                    when (it.state) {
                        DeliveryState.LIMITED -> "$who · " + stringResource(R.string.wp_limited)
                        DeliveryState.FAILED -> "$who · " + stringResource(R.string.wp_failed)
                        else -> stringResource(R.string.hub_wake, who)
                    }
                }
                HubRow(Glyphs.Prompt, post.title, targets.joinToString(" · ")) {
                    open(Screen.Work("projects", target = "post", id = post.id))
                }
            }
            items(review) { task ->
                val team = projects.team(task.id)
                val applicant = team.find { it.id == task.requestedBy }
                val detail = listOfNotNull(
                    if (applicant == null) stringResource(R.string.hub_review)
                    else stringResource(R.string.hub_requested, applicant.signature),
                    if (team.isEmpty()) null else stringResource(
                        R.string.wp_members_count, team.count { it.status == ProjectStatus.COMPLETED }, team.size,
                    ),
                )
                HubRow(Glyphs.Work, task.name, detail.joinToString(" · ")) { open(taskLink(task.id)) }
            }
            items(transfers) { file ->
                val links = file.attentionLinks
                val only = links.singleOrNull()
                val detail = when {
                    only == null -> stringResource(R.string.hub_locations, links.size)
                    only.status == LinkStatus.MISSING -> stringResource(R.string.hub_unwritten)
                    else -> statusLabel(only) + " · " + only.path
                }
                HubRow(if (file.folder) Glyphs.File else Glyphs.Document, file.name, fileDetail(file, detail)) {
                    val target = if (only?.status == LinkStatus.CONFLICT) "conflict" else "connections"
                    open(Screen.Work("vault", target = target, id = file.id, extra = only?.id ?: "attention"))
                }
            }
            items(attention) { execution(it) }
        }
        if (projects.projects.isEmpty()) item {
            HubRow(Glyphs.AssistantBoard, stringResource(R.string.wp_new_project)) {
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
                HubRow(Glyphs.Context, stringResource(R.string.journal_turns)) {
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
                HubRow(Glyphs.Document, file.name, fileDetail(file, Instant.ofEpochMilli(file.modifiedAt).toLocalDateTime())) {
                    open(fileLink(file.id))
                }
            }
        }
        item {
            HubRow(Glyphs.AssistantBoard, stringResource(R.string.hub_runs)) {
                open(Screen.Work("runs", conversation))
            }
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
