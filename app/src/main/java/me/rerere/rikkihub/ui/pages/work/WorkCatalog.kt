package me.rerere.rikkihub.ui.pages.work

import android.content.Context
import android.widget.Toast
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Star
import me.rerere.rikkihub.ui.theme.AppIcon
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import android.content.SharedPreferences
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyListState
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
import kotlinx.coroutines.Job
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
import kotlin.uuid.Uuid
import me.rerere.rikkihub.ui.pages.chat.ReplyResult
import me.rerere.rikkihub.ui.pages.search.resolveSearchMatchText
import me.rerere.rikkihub.data.vault.WorkVault
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.TabletSession
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.utils.toLocalDateTime
import org.koin.compose.koinInject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicLong

private const val CATALOG_PAGE_SIZE = 60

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
    val matchText: String = "",
    val matchOffset: Int = 0,
) {
    val glyph get() = when (kind) {
        Kind.PROJECT -> Glyphs.AssistantBoard
        Kind.TASK -> Glyphs.Work
        Kind.CHAT -> Glyphs.Companion
        Kind.POST -> Glyphs.Prompt
        Kind.FILE -> if (folder) Glyphs.File else Glyphs.Document
        Kind.CONTEXT -> Glyphs.Context
    }
}

private data class CatalogBaseResult(
    val otherHits: List<Hit>,
    val titleHits: List<Hit>,
    val hasMoreTitles: Boolean,
    val requestHits: List<Hit>,
    val hasMoreRequests: Boolean,
)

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

private fun Hit.localizeOrigin(context: Context): Hit {
    if (origin.isBlank()) return this
    return copy(
        origin = when (kind) {
            Kind.CONTEXT -> when (origin) {
                "main" -> context.getString(R.string.journal_main)
                "companion" -> context.getString(R.string.journal_companion)
                "compression" -> context.getString(R.string.hub_compressed)
                else -> if (origin.startsWith("expert:")) context.getString(R.string.tool_ui_subagent_default) else ""
            }
            Kind.FILE -> when (origin) {
                "device" -> context.getString(R.string.hub_device)
                "restore", "backup" -> context.getString(R.string.hub_restored)
                "document", "conversation" -> context.getString(R.string.hub_chats)
                "workspace" -> context.getString(R.string.vault_workspace)
                "user" -> context.getString(R.string.wp_user)
                else -> ""
            }
            else -> origin
        }
    )
}

private fun messageHitKey(route: Screen.Work): String =
    "${route.conversationId.orEmpty()}:${route.id.orEmpty()}:${route.extra.orEmpty()}"

private suspend fun collectBaseHits(
    context: Context,
    text: String,
    kind: Kind?,
    projectScope: Boolean,
    projects: ProjectState,
    files: VaultState,
    vault: WorkVault,
    repo: ConversationRepository,
    conversations: ConversationDAO,
    history: String,
    titleLimit: Int,
    requestLimit: Int,
): CatalogBaseResult {
    fun accepts(type: Kind) = if (projectScope) type == Kind.PROJECT || type == Kind.TASK || type == Kind.POST
        else kind == null || kind == type
    fun matches(vararg fields: String) = fields.any { it.contains(text, ignoreCase = true) }
    fun project(target: String, id: String, extra: String? = null) =
        Screen.Work("projects", target = target, id = id, extra = extra, query = text)

    val otherHits = buildList {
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
                    status = if (e.attentionLinks.isNotEmpty()) -1 else 0).localizeOrigin(context))
            }
        }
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
    }

    var hasMoreTitles = false
    val titleHits = if (accepts(Kind.CHAT)) {
        val members = projects.members.associateBy { it.conversationId }
        val rows = conversations.workTitles(text, titleLimit + 1)
        hasMoreTitles = rows.size > titleLimit
        rows.take(titleLimit).map { row ->
            Hit(Kind.CHAT, Screen.Work("chat", row.id), row.title, members[row.id]?.signature.orEmpty(), row.updateAt)
        }
    } else emptyList()

    var hasMoreRequests = false
    val requestHits = if (accepts(Kind.CONTEXT)) {
        val rawRequests = ContextJournal.searchRequests(text, requestLimit + 1)
        hasMoreRequests = rawRequests.size > requestLimit
        val shownRequests = rawRequests.take(requestLimit)
        val names = repo.getActiveConversationSummaries(shownRequests.map { it.conversationId.toString() })
        shownRequests.mapNotNull { hit ->
            val id = hit.conversationId.toString()
            val chat = names[id] ?: return@mapNotNull null
            Hit(Kind.CONTEXT, Screen.Work("context", id, "request", hit.anchor, hit.runId, text),
                hit.title.ifBlank { chat.title }, chat.title, hit.createdAt, hit.role).localizeOrigin(context)
        }
    } else emptyList()

    return CatalogBaseResult(
        otherHits = otherHits,
        titleHits = titleHits,
        hasMoreTitles = hasMoreTitles,
        requestHits = requestHits,
        hasMoreRequests = hasMoreRequests,
    )
}

@Composable
private fun Choices(items: List<String>, selection: Int, choose: (Int) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        items.forEachIndexed { index, title ->
            FilterChip(selected = index == selection, onClick = { choose(index) }, label = { Text(title) })
        }
    }
}

/** 换搜索词后，仍在生效的 [selected] 可能不在 [values] 里，照样列出并保持选中。 */
@Composable
internal fun ValueChoices(all: String, values: List<String>, selected: String, choose: (String) -> Unit) {
    val items = if (selected.isEmpty() || selected in values) values else (values + selected).sorted()
    Choices(listOf(all) + items, items.indexOf(selected) + 1) { choose(items.getOrNull(it - 1).orEmpty()) }
}

@Composable
internal fun WorkCatalog(route: Screen.Work, open: (Screen.Work) -> Unit) {
    var local by rememberSaveable { mutableStateOf(route.target == "projects" || route.target == "vault") }
    val projectScope = local && route.target == "projects"
    var group by rememberSaveable { mutableIntStateOf(if (route.tab == "organize") 1 else 0) }
    val nav = LocalNavController.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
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
    var filter by rememberSaveable { mutableStateOf(route.tab == "organize") }
    var period by rememberSaveable { mutableIntStateOf(0) }
    var order by rememberSaveable { mutableIntStateOf(0) }
    var origin by rememberSaveable { mutableStateOf("") }
    var type by rememberSaveable { mutableStateOf("") }
    var tag by rememberSaveable { mutableStateOf("") }
    var editing by remember { mutableStateOf<Hit?>(null) }
    val history = stringResource(R.string.hub_history)
    val query = input.trim()
    val kind = if (local && !projectScope) Kind.FILE else Kind.entries.getOrNull(selected - 1)
    val acceptsChat = !projectScope && (kind == null || kind == Kind.CHAT)
    val list = rememberSaveable(query, kind, projectScope, group, period, order, type, origin, tag,
        saver = LazyListState.Saver) { LazyListState() }

    val baseSerial = remember { AtomicLong(0L) }
    val messageSerial = remember { AtomicLong(0L) }
    var messageLoadMoreJob by remember { mutableStateOf<Job?>(null) }

    var titleLimit by remember(query, kind, projectScope) { mutableIntStateOf(CATALOG_PAGE_SIZE) }
    var requestLimit by remember(query, kind, projectScope) { mutableIntStateOf(CATALOG_PAGE_SIZE) }
    var baseRetryNonce by remember(query, kind, projectScope) { mutableIntStateOf(0) }
    var otherHits by remember(query, kind, projectScope) { mutableStateOf<List<Hit>>(emptyList()) }
    var titleHits by remember(query, kind, projectScope) { mutableStateOf<List<Hit>>(emptyList()) }
    var requestHits by remember(query, kind, projectScope) { mutableStateOf<List<Hit>>(emptyList()) }
    var hasMoreTitles by remember(query, kind, projectScope) { mutableStateOf(false) }
    var hasMoreRequests by remember(query, kind, projectScope) { mutableStateOf(false) }
    var baseLoading by remember(query, kind, projectScope) { mutableStateOf(true) }
    var baseError by remember(query, kind, projectScope) { mutableStateOf(false) }

    var messageHits by remember(query, kind, projectScope) { mutableStateOf<List<Hit>>(emptyList()) }
    var messageOffset by remember(query, kind, projectScope) { mutableIntStateOf(0) }
    var hasMoreMessages by remember(query, kind, projectScope) { mutableStateOf(false) }
    var messageLoading by remember(query, kind, projectScope) { mutableStateOf(false) }
    var messageLoadingMore by remember(query, kind, projectScope) { mutableStateOf(false) }
    var messageError by remember(query, kind, projectScope) { mutableStateOf(false) }
    var messageInitialDone by remember(query, kind, projectScope) { mutableStateOf(false) }
    var messageRetryNonce by remember(query, kind, projectScope) { mutableIntStateOf(0) }

    DisposableEffect(query, kind, projectScope) {
        onDispose {
            messageSerial.incrementAndGet()
            messageLoadMoreJob?.cancel()
            messageLoadMoreJob = null
        }
    }

    val journal = !local && (kind == null || kind == Kind.CONTEXT)
    LaunchedEffect(query, kind, projectScope, state, files, if (journal) changes else 0L, titleLimit, requestLimit, baseRetryNonce) {
        val serial = baseSerial.incrementAndGet()
        baseLoading = true
        baseError = false
        if (query.isNotEmpty() && titleLimit == CATALOG_PAGE_SIZE && requestLimit == CATALOG_PAGE_SIZE && baseRetryNonce == 0) {
            delay(200)
        }
        if (serial != baseSerial.get()) return@LaunchedEffect
        try {
            val result = withContext(Dispatchers.Default) {
                collectBaseHits(
                    context = context,
                    text = query,
                    kind = kind,
                    projectScope = projectScope,
                    projects = state,
                    files = files,
                    vault = vault,
                    repo = repo,
                    conversations = conversations,
                    history = history,
                    titleLimit = titleLimit,
                    requestLimit = requestLimit,
                )
            }
            if (serial != baseSerial.get()) return@LaunchedEffect
            otherHits = result.otherHits
            titleHits = result.titleHits
            hasMoreTitles = result.hasMoreTitles
            requestHits = result.requestHits
            hasMoreRequests = result.hasMoreRequests
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (serial == baseSerial.get()) {
                baseError = true
            }
        } finally {
            if (serial == baseSerial.get()) {
                baseLoading = false
            }
        }
    }

    LaunchedEffect(query, kind, projectScope, messageRetryNonce) {
        val serial = messageSerial.incrementAndGet()
        messageLoadMoreJob?.cancel()
        messageLoadMoreJob = null
        messageLoadingMore = false
        if (!acceptsChat || query.isBlank()) {
            messageHits = emptyList()
            messageOffset = 0
            hasMoreMessages = false
            messageError = false
            messageLoading = false
            messageInitialDone = true
            return@LaunchedEffect
        }
        messageLoading = true
        messageError = false
        if (messageRetryNonce == 0) delay(200)
        if (serial != messageSerial.get()) return@LaunchedEffect
        try {
            val fetched = withContext(Dispatchers.Default) {
                repo.searchMessages(keyword = query, offset = 0, limit = CATALOG_PAGE_SIZE + 1)
            }
            if (serial != messageSerial.get()) return@LaunchedEffect
            val page = fetched.take(CATALOG_PAGE_SIZE)
            val seen = HashSet<String>(page.size)
            messageHits = page.mapNotNull { item ->
                val hitRoute = Screen.Work("chat", item.conversationId, id = item.nodeId, extra = item.messageId)
                if (!seen.add(messageHitKey(hitRoute))) return@mapNotNull null
                Hit(
                    kind = Kind.CHAT,
                    route = hitRoute,
                    title = item.title,
                    detail = item.snippet,
                    time = item.updateAt.toEpochMilli(),
                    matchText = resolveSearchMatchText(item, query),
                    matchOffset = item.matchOffset,
                )
            }
            messageOffset = page.size
            hasMoreMessages = fetched.size > CATALOG_PAGE_SIZE
            messageInitialDone = true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (serial == messageSerial.get()) {
                messageError = true
            }
        } finally {
            if (serial == messageSerial.get()) {
                messageLoading = false
            }
        }
    }

    fun loadMoreMessages() {
        if (!acceptsChat || query.isBlank() || !hasMoreMessages || messageLoading || messageLoadingMore) return
        val serial = messageSerial.get()
        val currentOffset = messageOffset
        val currentQuery = query
        messageLoadingMore = true
        messageError = false
        messageLoadMoreJob = scope.launch {
            try {
                val fetched = withContext(Dispatchers.Default) {
                    repo.searchMessages(keyword = currentQuery, offset = currentOffset, limit = CATALOG_PAGE_SIZE + 1)
                }
                if (serial != messageSerial.get()) return@launch
                val page = fetched.take(CATALOG_PAGE_SIZE)
                val seen = messageHits.mapTo(HashSet(messageHits.size + page.size)) { messageHitKey(it.route) }
                val appended = page.mapNotNull { item ->
                    val hitRoute = Screen.Work("chat", item.conversationId, id = item.nodeId, extra = item.messageId)
                    if (!seen.add(messageHitKey(hitRoute))) return@mapNotNull null
                    Hit(
                        kind = Kind.CHAT,
                        route = hitRoute,
                        title = item.title,
                        detail = item.snippet,
                        time = item.updateAt.toEpochMilli(),
                        matchText = resolveSearchMatchText(item, currentQuery),
                        matchOffset = item.matchOffset,
                    )
                }
                messageHits = messageHits + appended
                messageOffset = currentOffset + page.size
                hasMoreMessages = fetched.size > CATALOG_PAGE_SIZE
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (serial == messageSerial.get()) {
                    messageError = true
                }
            } finally {
                if (serial == messageSerial.get()) {
                    messageLoadingMore = false
                }
            }
        }
    }

    val hits = remember(otherHits, titleHits, messageHits, requestHits) {
        otherHits + titleHits + messageHits + requestHits
    }
    val more = hasMoreTitles || hasMoreMessages || hasMoreRequests
    val loading = baseLoading || messageLoading || messageLoadingMore
    val error = baseError || messageError

    fun loadMore() {
        if (baseError) {
            baseRetryNonce++
        } else {
            if (hasMoreTitles && !baseLoading) titleLimit += CATALOG_PAGE_SIZE
            if (hasMoreRequests && !baseLoading) requestLimit += CATALOG_PAGE_SIZE
        }
        if (hasMoreMessages && !messageLoading && !messageLoadingMore) loadMoreMessages()
    }

    fun retry() {
        if (baseError) baseRetryNonce++
        if (messageError) {
            if (messageInitialDone && hasMoreMessages) loadMoreMessages()
            else messageRetryNonce++
        }
    }
    val extensions = remember(hits) {
        hits.filter { it.kind == Kind.FILE && !it.folder }.mapNotNull {
            it.title.substringAfterLast('.', "").lowercase().ifBlank { null }
        }.distinct().sorted()
    }
    val origins = remember(hits) { hits.map { it.origin }.filter { it.isNotBlank() }.distinct().sorted() }
    val tags = remember(hits) { hits.flatMap { it.tags }.distinct().sorted() }
    val recent = prefs.recent()
    val visible = remember(hits, group, order, period, type, origin, tag, recent) {
        val since = if (period == 0) 0L else LocalDate.now().minusDays(listOf(0L, 0L, 6L, 29L)[period])
            .atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val filtered = hits.filter { hit ->
            hit.time >= since && (origin.isEmpty() || origin == hit.origin) &&
                (type.isEmpty() || hit.kind == Kind.FILE && hit.title.endsWith(".$type", true)) &&
                (when (group) {
                    1 -> hit.starred
                    2 -> hit.pinned
                    3 -> if (tag.isEmpty()) hit.tags.isNotEmpty() else tag in hit.tags
                    4 -> hit.archived
                    5 -> hit.route.id in recent
                    else -> true
                })
        }
        when {
            group == 5 -> filtered.sortedBy { recent.indexOf(it.route.id) }
            order == 1 -> filtered.sortedByDescending { it.created }
            order == 2 -> filtered.sortedBy { it.title.lowercase() }
            order == 3 -> filtered.sortedByDescending { it.size }
            order == 4 -> filtered.sortedWith(compareBy<Hit> { it.status }.thenByDescending { it.pinned }
                .thenByDescending { it.starred }.thenBy { it.archived })
            else -> filtered.sortedByDescending { it.time }
        }
    }
    val hint = stringResource(when {
        projectScope -> R.string.hub_search_projects
        local -> R.string.hub_search_files
        else -> R.string.hub_search
    })
    WorkHeading(hint, search = false)
    fun expandScope() {
        local = false
        selected = 0
        group = 0
        type = ""
        tag = ""
        origin = ""
        period = 0
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                input, { input = it }, Modifier.weight(1f).testTag("work_query"),
                singleLine = true, placeholder = { Text(hint) },
            )
            IconButton(onClick = { filter = !filter }) {
                GlyphIcon(Glyphs.Options, stringResource(R.string.hub_filter))
            }
        }
        if (local) {
            TextButton(onClick = ::expandScope) {
                Text(if (query.isEmpty()) stringResource(R.string.hub_search) else stringResource(R.string.hub_search_all, query))
            }
        } else {
            Choices(scopes.map { stringResource(it) }, selected) {
                selected = it
                origin = ""
                type = ""
                tag = ""
            }
        }
        if (filter || group != 0) Choices(groups.map { stringResource(it) }, group) {
            group = it
            tag = ""
        }
        if (group == 3) ValueChoices(stringResource(R.string.hub_all), tags, tag) { tag = it }
        if (!filter && (period != 0 || type.isNotBlank() || origin.isNotBlank() || order != 0)) {
            TextButton(onClick = { period = 0; type = ""; origin = ""; order = 0 }) {
                Text(stringResource(R.string.hub_reset_filters))
            }
        }
        if (filter) {
            Column(Modifier.heightIn(max = 192.dp).verticalScroll(rememberScrollState())) {
                Choices(orders.map { stringResource(it) }, order) { order = it }
                Choices(periods.map { stringResource(it) }, period) { period = it }
                if (extensions.isNotEmpty() || type.isNotBlank()) {
                    ValueChoices(stringResource(R.string.hub_types), extensions, type) { type = it }
                }
                if (origins.isNotEmpty() || origin.isNotBlank()) {
                    ValueChoices(stringResource(R.string.hub_sources), origins, origin) { origin = it }
                }
            }
        }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (error) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.work_error), color = MaterialTheme.colorScheme.error)
                TextButton(onClick = ::retry) { Text(stringResource(R.string.chat_page_voice_retry)) }
            }
        }
        if (visible.isEmpty() && !loading && !error) {
            val narrowed = query.isNotEmpty() || period != 0 || type.isNotEmpty() || origin.isNotEmpty() || tag.isNotEmpty()
            Text(stringResource(if (narrowed) R.string.board_catalog_no_results else R.string.work_empty))
        }
        LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(bottom = 16.dp)) {
            items(visible) { hit ->
                @Composable fun resultRow(select: () -> Unit) {
                    HubRow(
                        hit.glyph, hit.title.ifBlank { stringResource(hit.kind.label) },
                        listOf(stringResource(hit.kind.label), hit.detail, hit.origin, Instant.ofEpochMilli(hit.time).toLocalDateTime())
                            .filter { it.isNotBlank() }.joinToString(" · "),
                        trailing = {
                            if (hit.kind == Kind.PROJECT || hit.kind == Kind.TASK || hit.kind == Kind.FILE) IconButton(onClick = { editing = hit }) {
                                GlyphIcon(Glyphs.Actions, stringResource(R.string.hub_organize))
                            }
                        },
                        onClick = select,
                    )
                }
                val route = hit.route
                if (route.tab == "chat" && route.id != null && route.conversationId != null) {
                    val chatId = Uuid.parse(route.conversationId)
                    val nodeId = Uuid.parse(route.id)
                    ReplyResult(
                        chatId,
                        nodeId,
                        route.extra?.let(Uuid::parseOrNull),
                        open = { selectedMessage ->
                            nav.openChatJump(
                                screen = Screen.Chat(route.conversationId, nodeId = route.id),
                                jump = TabletSession.Jump(
                                    chat = chatId,
                                    node = nodeId,
                                    message = selectedMessage?.toString(),
                                    matchText = hit.matchText,
                                    matchOffset = hit.matchOffset,
                                ),
                                clearBackStack = false,
                            )
                        },
                    ) { select -> resultRow(select) }
                } else resultRow {
                    if (route.tab == "chat") nav.navigate(Screen.Chat(checkNotNull(route.conversationId)))
                    else open(route)
                }
                if (hit.tags.isNotEmpty()) Row(Modifier.padding(start = 36.dp).horizontalScroll(rememberScrollState())) {
                    for (name in hit.tags) Text(
                        name, Modifier.padding(end = 10.dp), color = Color(palette[prefs.getInt("tag:$name", 0)]),
                        style = MaterialTheme.typography.labelSmall, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (more) item {
                TextButton(enabled = !loading, onClick = ::loadMore) { Text(stringResource(R.string.hub_load)) }
            }
        }
    }
    editing?.let { hit -> OrganizeDialog(hit, prefs, projects, vault) { editing = null } }
}

@Composable
internal fun WorkOrganize(route: Screen.Work, menu: @Composable (() -> Unit) -> Unit) {
    val vault = koinInject<WorkVault>()
    val projects = koinInject<ProjectStore>()
    val hit = if (route.tab == "vault") {
        val state by vault.state.collectAsStateWithLifecycle()
        val file = state.entries.find { it.id == route.id } ?: return
        Hit(Kind.FILE, route, file.name, "", file.modifiedAt, tags = file.tags,
            pinned = file.pinned, starred = file.starred, archived = file.archived)
    } else {
        val state by projects.state.collectAsStateWithLifecycle()
        if (route.target == "project") {
            val project = state.projects.find { it.id == route.id } ?: return
            Hit(Kind.PROJECT, route, project.name, "", project.updatedAt, tags = project.tags,
                pinned = project.pinned, starred = project.starred, archived = project.archived)
        } else {
            val task = state.tasks.find { it.id == route.id } ?: return
            Hit(Kind.TASK, route, task.name, "", task.updatedAt, tags = task.tags,
                pinned = task.pinned, starred = task.starred, archived = task.archived)
        }
    }
    val context = LocalContext.current
    var editing by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    IconToggleButton(checked = hit.starred, enabled = !saving, onCheckedChange = { checked ->
        saving = true
        scope.launch {
            try {
                val id = checkNotNull(route.id)
                if (hit.kind == Kind.FILE) vault.organize(id, hit.pinned, checked, hit.archived, hit.tags)
                else projects.organize(id, hit.pinned, checked, hit.archived, hit.tags)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                Toast.makeText(context, R.string.work_error, Toast.LENGTH_SHORT).show()
            } finally {
                saving = false
            }
        }
    }) {
        AppIcon(HugeIcons.Star, stringResource(R.string.hub_star), Modifier.size(20.dp),
            if (hit.starred) MaterialTheme.colorScheme.tertiary else LocalContentColor.current.copy(alpha = .65f))
    }
    menu { editing = true }
    if (editing) OrganizeDialog(hit, context.getSharedPreferences("work_organizer", Context.MODE_PRIVATE), projects, vault) {
        editing = false
    }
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
            }) { Text(stringResource(R.string.common_save)) }
        },
        dismissButton = { TextButton(enabled = !saving, onClick = close) { Text(stringResource(R.string.cancel)) } },
    )
}
