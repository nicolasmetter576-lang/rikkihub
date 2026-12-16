package me.rerere.rikkihub.ui.pages.work

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.db.dao.ConversationDAO
import me.rerere.rikkihub.data.projects.ProjectState
import me.rerere.rikkihub.data.projects.ProjectStatus
import me.rerere.rikkihub.data.projects.ProjectStore
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.vault.VaultState
import me.rerere.rikkihub.data.vault.WorkVault
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.utils.toLocalDateTime
import org.koin.compose.koinInject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

private enum class Kind(val label: Int) {
    PROJECT(R.string.hub_projects), TASK(R.string.hub_tasks), CHAT(R.string.hub_chats),
    POST(R.string.hub_messages), FILE(R.string.work_documents), CONTEXT(R.string.hub_context),
}

private data class Hit(
    val kind: Kind,
    val route: Screen.Work,
    val title: String,
    val detail: String,
    val time: Long,
    val origin: String = "",
    val tags: List<String> = emptyList(),
    val pinned: Boolean = false,
    val starred: Boolean = false,
    val archived: Boolean = false,
    val size: Long = 0L,
    val created: Long = time,
    val folder: Boolean = false,
    val status: Int = 0,
) {
    val glyph get() = when (kind) {
        Kind.PROJECT -> Glyphs.AssistantBoard
        Kind.TASK -> Glyphs.Work
        Kind.CHAT -> Glyphs.Companion
        Kind.POST -> Glyphs.Prompt
        Kind.FILE -> Glyphs.File
        Kind.CONTEXT -> Glyphs.Context
    }
}

private val palette = listOf(0xff29846e, 0xff466eb3, 0xffa36318, 0xff98569b, 0xffb64e5a, 0xff627484)
private val scopes = listOf(R.string.hub_all) + Kind.entries.map { it.label }
private val groups = listOf(R.string.hub_all, R.string.hub_star, R.string.hub_pin, R.string.hub_tags, R.string.hub_archive, R.string.hub_visited)
private val orders = listOf(R.string.hub_modified, R.string.hub_created, R.string.hub_name, R.string.hub_size, R.string.hub_status)
private val periods = listOf(R.string.hub_anytime, R.string.hub_today, R.string.hub_week, R.string.hub_month)

private fun SharedPreferences.recent() = getString("recent", null)?.split(',').orEmpty()

internal fun recordWorkVisit(context: Context, route: Screen.Work) {
    if (route.target !in listOf("project", "task", "entry")) return
    val id = route.id ?: return
    val prefs = context.getSharedPreferences("work_organizer", Context.MODE_PRIVATE)
    prefs.edit { putString("recent", (listOf(id) + prefs.recent().filter { it != id }).take(60).joinToString(",")) }
}

private suspend fun collectHits(
    text: String,
    kind: Kind?,
    organize: Boolean,
    projects: ProjectState,
    files: VaultState,
    vault: WorkVault,
    repo: ConversationRepository,
    conversations: ConversationDAO,
    history: String,
    limit: Int,
): List<Hit> = buildList {
    fun accepts(type: Kind) = kind == null || kind == type
    fun matches(vararg fields: String) = fields.any { it.contains(text, ignoreCase = true) }
    fun project(target: String, id: String, extra: String? = null) =
        Screen.Work("projects", target = target, id = id, extra = extra, query = text)
    if (accepts(Kind.PROJECT)) {
        for (p in projects.projects) if (matches(p.name, p.description, *p.tags.toTypedArray())) {
            add(Hit(Kind.PROJECT, project("project", p.id), p.name, p.description, p.updatedAt,
                tags = p.tags, pinned = p.pinned, starred = p.starred, archived = p.archived))
        }
    }
    if (accepts(Kind.TASK)) {
        val parents = projects.projects.associate { it.id to it.name }
        for (t in projects.tasks) if (matches(t.name, t.progress, t.description, *t.tags.toTypedArray())) {
            add(Hit(Kind.TASK, project("task", t.id), t.name, t.progress.ifBlank { t.description },
                t.updatedAt, parents[t.projectId].orEmpty(), t.tags, t.pinned, t.starred, t.archived,
                status = if (t.status == ProjectStatus.BLOCKED || t.status == ProjectStatus.REVIEW) -1 else t.status.ordinal))
        }
    }
    if (accepts(Kind.FILE)) {
        val entries = if (text.isBlank()) files.entries else vault.search(text)
        val found = entries.mapTo(hashSetOf()) { it.id }
        for (e in files.entries) {
            if (!files.visible(e) || (e.id !in found && !e.tags.any { matches(it) })) continue
            add(Hit(Kind.FILE, Screen.Work("vault", target = "entry", id = e.id, query = text),
                e.name, e.parentId?.let(files::path).orEmpty(), e.modifiedAt,
                e.versions.lastOrNull()?.source?.substringBefore('/').orEmpty(), e.tags, e.pinned,
                e.starred, e.archived, e.versions.lastOrNull()?.size ?: 0, e.createdAt, e.folder,
                status = if (e.links.any { it.pending }) -1 else 0))
        }
    }
    if (organize) return@buildList
    if (accepts(Kind.POST)) {
        val names = projects.tasks.associate { it.id to it.name }
        for (post in projects.posts) {
            if (!post.active || !matches(post.title, post.body, post.author)) continue
            add(Hit(Kind.POST, project("post", post.id), post.title, names[post.taskId].orEmpty(),
                post.updatedAt, post.author))
        }
        if (text.isNotBlank()) for (revision in projects.history) {
            val post = revision.post
            if (!matches(post.title, post.body, post.author)) continue
            add(Hit(Kind.POST, project("history", post.taskId, revision.id), post.title,
                history + " · v" + post.revision + " · " + names[post.taskId].orEmpty(), revision.time, post.author))
        }
    }
    if (accepts(Kind.CHAT)) {
        val members = projects.members.associateBy { it.conversationId }
        for (row in conversations.workTitles(text, limit)) {
            add(Hit(Kind.CHAT, Screen.Work("chat", row.id), row.title, members[row.id]?.signature.orEmpty(), row.updateAt))
        }
        for (item in repo.searchMessages(text).take(limit)) {
            add(Hit(Kind.CHAT, Screen.Work("chat", item.conversationId, id = item.nodeId), item.title, item.snippet, item.updateAt.toEpochMilli()))
        }
    }
    if (accepts(Kind.CONTEXT)) {
        val requests = ContextJournal.searchRequests(text, limit)
        val names = repo.getActiveConversationSummaries(requests.map { it.conversationId.toString() })
        for (hit in requests) {
            val id = hit.conversationId.toString()
            val chat = names[id] ?: continue
            add(Hit(Kind.CONTEXT, Screen.Work("context", id, "request", hit.anchor, hit.runId, text),
                hit.title.ifBlank { chat.title }, chat.title, hit.createdAt, hit.role))
        }
    }
}

@Composable
private fun Choices(items: List<String>, selection: Int, choose: (Int) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        items.forEachIndexed { index, title ->
            FilterChip(selected = index == selection, onClick = { choose(index) }, label = { Text(title) })
        }
    }
}

@Composable
internal fun WorkCatalog(route: Screen.Work, open: (Screen.Work) -> Unit) {
    val organize = route.tab == "organize"
    val nav = LocalNavController.current
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("work_organizer", Context.MODE_PRIVATE) }
    val projects = koinInject<ProjectStore>()
    val vault = koinInject<WorkVault>()
    val repo = koinInject<ConversationRepository>()
    val conversations = koinInject<ConversationDAO>()
    val state by projects.state.collectAsStateWithLifecycle()
    val files by vault.state.collectAsStateWithLifecycle()
    val changes by ContextJournal.changes.collectAsStateWithLifecycle()
    var input by rememberSaveable { mutableStateOf(route.query) }
    var selected by rememberSaveable { mutableIntStateOf(0) }
    var filter by rememberSaveable { mutableStateOf(false) }
    var period by rememberSaveable { mutableIntStateOf(0) }
    var order by rememberSaveable { mutableIntStateOf(0) }
    var origin by rememberSaveable { mutableStateOf("") }
    var type by rememberSaveable { mutableStateOf("") }
    var tag by rememberSaveable { mutableStateOf("") }
    var loading by remember { mutableStateOf(true) }
    var editing by remember { mutableStateOf<Hit?>(null) }
    var limit by rememberSaveable { mutableIntStateOf(60) }
    var error by remember { mutableStateOf(false) }
    var hits by remember { mutableStateOf(emptyList<Hit>()) }
    val history = stringResource(R.string.hub_history)
    val list = rememberLazyListState()
    val query = input.trim()
    val kind = if (organize) null else Kind.entries.getOrNull(selected - 1)
    val journal = !organize && (kind == null || kind == Kind.CONTEXT)
    LaunchedEffect(query, kind, state, files, if (journal) changes else 0L, limit) {
        loading = true
        error = false
        if (query.isNotEmpty()) delay(200)
        try {
            hits = withContext(Dispatchers.Default) {
                collectHits(query, kind, organize, state, files, vault, repo, conversations, history, limit)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            hits = emptyList()
            error = true
        }
        loading = false
    }
    val extensions = remember(hits) {
        hits.filter { it.kind == Kind.FILE && !it.folder }.mapNotNull {
            it.title.substringAfterLast('.', "").lowercase().ifBlank { null }
        }.distinct().sorted()
    }
    val origins = remember(hits) { hits.map { it.origin }.filter { it.isNotBlank() }.distinct().sorted() }
    val tags = remember(hits) { hits.flatMap { it.tags }.distinct().sorted() }
    val recent = prefs.recent()
    val visible = remember(hits, selected, order, period, type, origin, tag, recent) {
        val since = if (period == 0) 0L else LocalDate.now().minusDays(listOf(0L, 0L, 6L, 29L)[period])
            .atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val filtered = hits.filter { hit ->
            hit.time >= since && (origin.isEmpty() || origin == hit.origin) &&
                (type.isEmpty() || hit.kind == Kind.FILE && hit.title.endsWith(".$type", true)) &&
                (!organize || when (selected) {
                    1 -> hit.starred
                    2 -> hit.pinned
                    3 -> if (tag.isEmpty()) hit.tags.isNotEmpty() else tag in hit.tags
                    4 -> hit.archived
                    5 -> hit.route.id in recent
                    else -> !hit.archived
                })
        }
        when {
            organize && selected == 5 -> filtered.sortedBy { recent.indexOf(it.route.id) }
            order == 1 -> filtered.sortedByDescending { it.created }
            order == 2 -> filtered.sortedBy { it.title.lowercase() }
            order == 3 -> filtered.sortedByDescending { it.size }
            order == 4 -> filtered.sortedWith(compareBy<Hit> { it.status }.thenByDescending { it.pinned }
                .thenByDescending { it.starred }.thenBy { it.archived })
            else -> filtered.sortedByDescending { it.time }
        }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                input, { input = it; limit = 60 }, Modifier.weight(1f).testTag("work_query"),
                singleLine = true, placeholder = { Text(stringResource(R.string.hub_search)) },
            )
            IconButton(onClick = { filter = !filter }) {
                GlyphIcon(Glyphs.Options, stringResource(R.string.hub_filter))
            }
        }
        Choices((if (organize) groups else scopes).map { stringResource(it) }, selected) {
            selected = it
            origin = ""
            type = ""
            tag = ""
        }
        if (organize && selected == 3) {
            Choices(listOf(stringResource(R.string.hub_all)) + tags, tags.indexOf(tag) + 1) {
                tag = tags.getOrNull(it - 1).orEmpty()
            }
        }
        if (filter) {
            Column(Modifier.heightIn(max = 192.dp).verticalScroll(rememberScrollState())) {
                Choices(orders.map { stringResource(it) }, order) { order = it }
                Choices(periods.map { stringResource(it) }, period) { period = it }
                if (extensions.isNotEmpty() || type.isNotBlank()) {
                    Choices(listOf(stringResource(R.string.hub_types)) + extensions, extensions.indexOf(type) + 1) {
                        type = extensions.getOrNull(it - 1).orEmpty()
                    }
                }
                if (origins.isNotEmpty() || origin.isNotBlank()) {
                    Choices(listOf(stringResource(R.string.hub_sources)) + origins, origins.indexOf(origin) + 1) {
                        origin = origins.getOrNull(it - 1).orEmpty()
                    }
                }
            }
        }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (error) Text(stringResource(R.string.work_error), color = MaterialTheme.colorScheme.error)
        if (visible.isEmpty() && !loading && !error) Text(stringResource(R.string.work_empty))
        LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(bottom = 16.dp)) {
            items(visible) { hit ->
                HubRow(
                    hit.glyph, hit.title.ifBlank { stringResource(hit.kind.label) },
                    listOf(stringResource(hit.kind.label), hit.detail, hit.origin, Instant.ofEpochMilli(hit.time).toLocalDateTime())
                        .filter { it.isNotBlank() }.joinToString(" · "),
                    trailing = {
                        if (organize) IconButton(onClick = { editing = hit }) {
                            GlyphIcon(Glyphs.Actions, stringResource(R.string.hub_organize))
                        }
                    },
                ) {
                    if (hit.route.tab == "chat") nav.navigate(Screen.Chat(checkNotNull(hit.route.conversationId), nodeId = hit.route.id))
                    else open(hit.route)
                }
                if (hit.tags.isNotEmpty()) Row(Modifier.padding(start = 36.dp).horizontalScroll(rememberScrollState())) {
                    for (name in hit.tags) Text(
                        name, Modifier.padding(end = 10.dp), color = Color(palette[prefs.getInt("tag:$name", 0)]),
                        style = MaterialTheme.typography.labelSmall, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (!organize && hits.groupingBy { it.kind }.eachCount().any { (kind, count) ->
                kind in listOf(Kind.CHAT, Kind.CONTEXT) && count >= limit
            }) item { TextButton(onClick = { limit += 60 }) { Text(stringResource(R.string.hub_load)) } }
        }
    }
    editing?.let { hit -> OrganizeDialog(hit, prefs, projects, vault) { editing = null } }
}

@Composable
private fun OrganizeDialog(hit: Hit, prefs: SharedPreferences, projects: ProjectStore, vault: WorkVault, close: () -> Unit) {
    var pinned by remember { mutableStateOf(hit.pinned) }
    var starred by remember { mutableStateOf(hit.starred) }
    var archived by remember { mutableStateOf(hit.archived) }
    var input by remember { mutableStateOf(hit.tags.joinToString(", ")) }
    val tags = input.split(',', '，').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    val colors = remember { mutableStateMapOf<String, Int>() }
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    @Composable fun option(label: Int, value: Boolean, change: (Boolean) -> Unit) {
        Row(
            Modifier.fillMaxWidth().clickable { change(!value) }.heightIn(min = 42.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(stringResource(label))
            Switch(value, onCheckedChange = null)
        }
    }
    AlertDialog(
        onDismissRequest = { if (!saving) close() },
        title = { Text(hit.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                option(R.string.hub_star, starred) { starred = it }
                option(R.string.hub_pin, pinned) { pinned = it }
                option(R.string.hub_archive, archived) { archived = it }
                OutlinedTextField(input, { input = it }, label = { Text(stringResource(R.string.hub_tag_hint)) })
                for (tag in tags) {
                    val selection = colors[tag] ?: prefs.getInt("tag:$tag", 0)
                    Text(tag, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = 8.dp))
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        palette.forEachIndexed { index, color ->
                            Box(
                                Modifier.size(38.dp).clip(CircleShape).clickable { colors[tag] = index },
                                contentAlignment = Alignment.Center,
                            ) {
                                Box(Modifier.size(24.dp).background(Color(color), CircleShape))
                                if (selection == index) Text("✓", color = Color.White)
                            }
                        }
                    }
                }
                if (failed) Text(stringResource(R.string.work_error), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(enabled = !saving, onClick = {
                saving = true
                scope.launch {
                    try {
                        val id = checkNotNull(hit.route.id)
                        if (hit.kind == Kind.FILE) vault.organize(id, pinned, starred, archived, tags)
                        else projects.organize(id, pinned, starred, archived, tags)
                        prefs.edit { colors.forEach { (tag, index) -> if (tag in tags) putInt("tag:$tag", index) } }
                        close()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        failed = true
                        saving = false
                    }
                }
            }) { Text(stringResource(R.string.confirm)) }
        },
        dismissButton = { TextButton(enabled = !saving, onClick = close) { Text(stringResource(R.string.cancel)) } },
    )
}
