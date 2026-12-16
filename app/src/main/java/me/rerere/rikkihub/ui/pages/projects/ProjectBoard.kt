package me.rerere.rikkihub.ui.pages.projects

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.projects.*
import me.rerere.rikkihub.data.vault.VaultVersion
import me.rerere.rikkihub.data.vault.WorkVault
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.pages.work.HubRow
import me.rerere.rikkihub.ui.pages.work.LocalWorkWide
import me.rerere.rikkihub.ui.pages.work.WorkHeading
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.utils.toLocalDateTime
import org.koin.compose.koinInject

@Composable
internal fun DeliveryState.label() = stringResource(when (this) {
    DeliveryState.PENDING -> R.string.wp_needs_approval
    DeliveryState.APPROVED -> R.string.wp_approved
    DeliveryState.QUEUED -> R.string.wp_queued
    DeliveryState.AWAKE -> R.string.wp_awake
    DeliveryState.DELIVERED -> R.string.wp_delivered
    DeliveryState.LEFT -> R.string.wp_left
    DeliveryState.APPROVAL -> R.string.wp_busy
    DeliveryState.PAUSED -> R.string.wp_stopped
    DeliveryState.LIMITED -> R.string.wp_limited
    DeliveryState.FAILED -> R.string.wp_failed
    DeliveryState.RESTORED -> R.string.wp_no_reminder
})

@Composable
internal fun VaultVersion.projectLabel() = if (backup) stringResource(R.string.vault_backup) else "v$number"

@Composable
internal fun ProjectView.ProjectDirectory(project: WorkProject) {
    val tasks = state.tasks.filter { it.projectId == project.id }
    WorkHeading(stringResource(R.string.wp_project_directory), project.name) {
        SmallAction(R.string.wp_new_task) { show("newTask", project.id) }
    }
    var folded by rememberSaveable { mutableStateOf(listOf<String>()) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp, 6.dp)) {
        if (tasks.isEmpty()) item { Text(stringResource(R.string.wp_no_tasks)) }
        for (task in tasks) {
            item(task.id) {
                HubRow(Glyphs.Work, task.name, trailing = { GlyphIcon(Glyphs.Forward, null, size = 14.dp) }) {
                    show("board", task.id)
                }
            }
            val nodes = state.outline(task.id)
            items(nodes.filter { it.parents.none { parent -> parent.id in folded } }, key = { it.post.id }) { node ->
                val id = node.post.id
                OutlineRow(node, id in folded, current.id == id, onFold = {
                    folded = if (id in folded) folded - id else folded + id
                }) { show("post", id) }
            }
        }
    }
}

private sealed interface BoardLine {
    val key: String
    data class Entry(val node: BoardItem) : BoardLine { override val key get() = node.post.id }
    data class Group(val parent: String, val count: Int, val depth: Int) : BoardLine {
        override val key get() = "group/$parent"
    }
    data class Past(val record: ProjectHistory) : BoardLine { override val key get() = record.post.id }
}

private fun boardLines(
    outline: List<BoardItem>, processed: Map<String, List<ProjectHistory>>, folded: List<String>, groups: List<String>,
): List<BoardLine> = buildList {
    fun finish(parent: String, depth: Int) {
        val records = processed[parent] ?: return
        add(BoardLine.Group(parent, records.size, depth))
        if (parent in groups) records.forEach { add(BoardLine.Past(it)) }
    }
    val visible = outline.filter { it.parents.none { parent -> parent.id in folded } }
    visible.forEachIndexed { index, node ->
        add(BoardLine.Entry(node))
        val next = visible.getOrNull(index + 1)?.parents.orEmpty()
        val path = node.parents + node.post
        for (i in path.lastIndex downTo next.size) {
            val id = path[i].id
            if (id !in folded) finish(id, i + 1)
        }
    }
    finish("", 0)
}

@Composable
internal fun ProjectView.TaskBoard(task: ProjectTask, focus: String? = null) {
    if (route.target == "read") {
        Reader(task)
        return
    }
    val wide = LocalWorkWide.current
    val outline = remember(state.posts, task.id) { state.outline(task.id) }
    val done = remember(state.history, state.posts, task.id) {
        val ids = outline.mapTo(hashSetOf()) { it.post.id }
        state.processed(task.id).groupBy { it.post.parentId?.takeIf(ids::contains).orEmpty() }
    }
    val unseen = outline.filter { state.unread(it.post) }
    var folded by rememberSaveable { mutableStateOf(listOf<String>()) }
    var expanded by rememberSaveable { mutableStateOf(listOf<String>()) }
    var groups by rememberSaveable { mutableStateOf(listOf<String>()) }
    var sorting by rememberSaveable { mutableStateOf(false) }
    var locate by rememberSaveable(focus) { mutableStateOf(focus) }
    val scroll = rememberLazyListState()
    val rows = remember(outline, done, folded, groups) { boardLines(outline, done, folded, groups) }
    val hasChapters = outline.any { it.post.kind == PostKind.GUIDE }
    val firstLoose = outline.firstOrNull { it.unfiled }
    val missing = focus != null && outline.none { it.post.id == focus } &&
        done.values.none { section -> section.any { it.post.id == focus } }
    LaunchedEffect(locate, rows) {
        val id = locate ?: return@LaunchedEffect
        val parent = done.entries.firstOrNull { (_, entries) -> entries.any { it.post.id == id } }?.key
        if (parent != null && parent !in groups) groups = groups + parent
        val path = outline.firstOrNull { it.post.id == (parent ?: id) }
        val ancestors = path?.parents.orEmpty().map { it.id } + listOfNotNull(parent)
        folded = folded - ancestors.toSet()
        if (parent == null && id !in expanded) expanded = expanded + id
        val index = rows.indexOfFirst { it.key == id }
        if (index >= 0) {
            scroll.scrollToItem(index + 1)
            locate = null
        }
    }
    WorkHeading(stringResource(R.string.wp_directory), task.name) {
        IconButton({ show("settings", task.id) }) { GlyphIcon(Glyphs.Settings, stringResource(R.string.wp_rules)) }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        LazyColumn(Modifier.weight(1f), state = scroll) {
            item("controls") {
                if (missing) Text(stringResource(R.string.wp_unavailable), color = MaterialTheme.colorScheme.error)
                if (unseen.isNotEmpty()) TextButton(onClick = {
                    val id = unseen.first().post.id
                    if (wide) show("post", id) else locate = id
                }) { Text(stringResource(R.string.wp_updates, unseen.size)) }
                if (outline.none { it.post.kind == PostKind.BRIEF }) {
                    SmallAction(R.string.wp_write_brief) { show("write", task.id, "BRIEF") }
                }
                if (hasChapters) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.wp_counts, outline.count { it.post.kind == PostKind.GUIDE },
                        outline.count { it.post.kind == PostKind.HANDOFF }), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    if (outline.any { it.childCount > 0 }) {
                        SmallAction(if (folded.isEmpty()) R.string.wp_collapse else R.string.wp_expand) {
                            folded = if (folded.isEmpty()) outline.filter { it.childCount > 0 }.map { it.post.id } else emptyList()
                        }
                    }
                }
            }
            items(rows, key = { it.key }) { line ->
                when (line) {
                    is BoardLine.Entry -> {
                        val node = line.node
                        val p = node.post
                        if (hasChapters && node == firstLoose) Text(stringResource(R.string.wp_unfiled), style = MaterialTheme.typography.labelLarge)
                        val opened = !wide && p.id in expanded
                        OutlineRow(
                            node, p.id in folded, opened || wide && current.id == p.id,
                            onFold = { folded = if (p.id in folded) folded - p.id else folded + p.id },
                            sorting = if (sorting) outline else null,
                            hasChildren = node.childCount > 0 || done.containsKey(p.id),
                        ) {
                            if (wide) show("post", p.id) else expanded = if (opened) expanded - p.id else expanded + p.id
                        }
                        if (opened && !sorting) {
                            PostContent(p)
                            PostActions(node)
                        }
                    }
                    is BoardLine.Group -> {
                        val open = line.parent in groups
                        if (line.parent.isEmpty() && firstLoose == null && hasChapters) {
                            Text(stringResource(R.string.wp_unfiled), style = MaterialTheme.typography.labelLarge)
                        }
                        TextButton(
                            onClick = { groups = if (open) groups - line.parent else groups + line.parent },
                            modifier = Modifier.padding(start = (line.depth.coerceAtMost(5) * 16).dp),
                        ) {
                            GlyphIcon(if (open) Glyphs.Expand else Glyphs.Forward, null, size = 15.dp)
                            Text(stringResource(R.string.wp_done_count, line.count))
                        }
                    }
                    is BoardLine.Past -> {
                        val p = line.record.post
                        val context = LocalContext.current
                        Text(p.title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        PostContent(p, history = true)
                        SmallAction(R.string.wp_restore_board) { perform {
                            store.restore(line.record, p.revision + 1)
                            Toast.makeText(context, R.string.wp_restored, Toast.LENGTH_SHORT).show()
                            locate = p.id
                        } }
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (sorting) SmallAction(R.string.wp_finish) { sorting = false }
            else {
                ProjectMenu(
                    R.string.wp_add_guide to { show("write", task.id, "GUIDE") },
                    if (state.tasks.any { it.id != task.id }) R.string.wp_forward to { show("write", task.id, "FORWARD") } else null,
                    R.string.wp_project_directory to { show("books", task.projectId) },
                    R.string.hub_history to { show("history", task.id) },
                    if (outline.size > 1) R.string.wp_sort to { sorting = true; folded = emptyList() } else null,
                    R.string.wp_rules to { show("settings", task.id) },
                )
                Spacer(Modifier.weight(1f))
                Button({ show("write", task.id, "HANDOFF") }, shape = MaterialTheme.shapes.small) {
                    Text(stringResource(R.string.wp_write))
                }
            }
        }
    }
}

@Composable
private fun ProjectView.Reader(task: ProjectTask) {
    val members = state.team(task.id)
    var reader by rememberSaveable { mutableStateOf(route.extra ?: members.firstOrNull()?.id) }
    val actor = members.find { it.id == reader }
    var marked by rememberSaveable(reader) { mutableStateOf(listOf<String>()) }
    var reading by rememberSaveable(reader) { mutableStateOf(false) }
    val outline = state.outline(task.id)
    val picked = outline.filter { it.post.id in marked }
    WorkHeading(stringResource(R.string.wp_reader), task.name)
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(14.dp, 6.dp)) {
        item {
            ProjectPicker(R.string.wp_signature, members.map { it.id to it.signature }, reader) { reader = it }
            Text(stringResource(R.string.wp_reader_info), style = MaterialTheme.typography.bodySmall)
            task.budget?.let { Text(stringResource(R.string.wp_budget_note, it), style = MaterialTheme.typography.bodySmall) }
        }
        if (actor == null) item { Text(stringResource(R.string.wp_unavailable)) }
        else {
            items(outline, key = { it.post.id }) { node ->
                val id = node.post.id
                OutlineRow(node, false, id in marked, onFold = {}, actor = actor, hasChildren = false) {
                    marked = if (id in marked) marked - id else marked + id
                    reading = false
                }
            }
            item {
                Button(onClick = { reading = true }, enabled = picked.isNotEmpty()) {
                    Text(stringResource(R.string.wp_read, picked.size))
                }
            }
            if (reading) items(picked, key = { "body/${it.post.id}" }) { node ->
                Text((node.parents + node.post).joinToString(" › ") { it.title }, style = MaterialTheme.typography.titleSmall)
                val text = ContextJournal.policy(Uuid.parse(actor.conversationId)).applyTemporary("board/${node.post.id}", node.post.body)
                Text(text.ifBlank { stringResource(R.string.wp_excluded) }, Modifier.padding(vertical = 8.dp))
            }
        }
    }
}

@Composable
private fun ProjectView.OutlineRow(
    node: BoardItem, collapsed: Boolean, isCurrent: Boolean, onFold: () -> Unit,
    sorting: List<BoardItem>? = null, actor: ProjectMember? = null, hasChildren: Boolean = node.childCount > 0,
    activate: () -> Unit,
) {
    val p = node.post
    val main = MaterialTheme.colorScheme
    val brief = p.kind == PostKind.BRIEF
    val unread = actor == null && state.unread(p)
    val background = when {
        isCurrent -> main.primaryContainer
        brief -> main.surfaceContainerHigh
        else -> Color.Transparent
    }
    val ink = if (isCurrent) main.onPrimaryContainer else main.onSurface
    Row(
        Modifier.padding(start = (node.parents.size.coerceAtMost(5) * 16).dp, top = if (node.parents.isEmpty()) 3.dp else 0.dp)
            .fillMaxWidth().clip(MaterialTheme.shapes.small).background(background)
            .heightIn(min = if (brief) 40.dp else 36.dp).semantics { selected = isCurrent },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (hasChildren) IconButton(onFold, Modifier.size(32.dp, 36.dp)) {
            GlyphIcon(if (collapsed) Glyphs.Forward else Glyphs.Expand,
                stringResource(if (collapsed) R.string.wp_expand else R.string.wp_collapse), size = 16.dp)
        }
        Row(
            Modifier.weight(1f).heightIn(min = 36.dp).testTag("project_post_${p.id}")
                .clickable(enabled = sorting == null, onClick = activate).padding(end = 6.dp, top = 5.dp, bottom = 5.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (actor != null) Checkbox(isCurrent, null, modifier = Modifier.size(18.dp))
            if (unread) {
                val label = stringResource(R.string.wp_unread)
                Box(Modifier.size(7.dp).background(main.primary, CircleShape).semantics { contentDescription = label })
            }
            if (brief || node.number.isNotEmpty()) Text(if (brief) stringResource(R.string.wp_brief_title) else node.number,
                fontSize = 12.sp, color = if (isCurrent) ink else main.primary)
            Text(p.title, Modifier.weight(1f), color = ink, style = MaterialTheme.typography.bodyMedium.copy(
                fontWeight = if (p.kind != PostKind.HANDOFF || isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                fontSize = if (p.kind == PostKind.HANDOFF) 13.sp else 14.sp, lineHeight = 19.sp,
            ))
            val wait = p.mentions.any { it.needsApproval }
            val left = p.mentions.any { it.state == DeliveryState.LEFT }
            val hint = when {
                actor != null && actor.seen[p.id]?.substringBefore(':') == p.revision.toString() -> stringResource(R.string.wp_received)
                actor != null && p.mentions.any { it.memberId == actor.id } -> "@${actor.signature}"
                actor != null -> ""
                wait -> stringResource(R.string.wp_needs_approval)
                left -> stringResource(R.string.wp_not_sent)
                collapsed -> node.childCount.toString()
                p.kind == PostKind.HANDOFF -> p.author.ifBlank { stringResource(R.string.wp_user) }
                else -> ""
            }
            if (sorting == null && hint.isNotEmpty()) Text(hint, Modifier.widthIn(max = 70.dp), fontSize = 11.sp,
                maxLines = 2, color = if (left || wait) main.tertiary else main.onSurfaceVariant)
        }
        if (sorting != null && !brief) {
            val peers = sorting.filter { it.post.parentId == p.parentId && it.unfiled == node.unfiled && it.post.kind != PostKind.BRIEF }
            for (direction in listOf(-1, 1)) {
                IconButton(
                    onClick = { perform { store.reorder(p.id, direction) } }, enabled = peers.indexOf(node) + direction in peers.indices,
                    modifier = Modifier.size(34.dp),
                ) {
                    GlyphIcon(if (direction < 0) Glyphs.Collapse else Glyphs.Expand,
                        stringResource(if (direction < 0) R.string.wp_up else R.string.wp_down), size = 16.dp)
                }
            }
        }
    }
}

@Composable
internal fun ProjectView.PostPage(post: ProjectPost) {
    val task = state.task(post.taskId)
    val outline = state.outline(task.id)
    val index = outline.indexOfFirst { it.post.id == post.id }
    val node = outline[index]
    WorkHeading(post.title, task.name)
    ProjectForm {
        Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
            TextButton({ show("task", task.id) }) { Text(task.name) }
            node.parents.forEach { parent ->
                GlyphIcon(Glyphs.Forward, null, size = 12.dp)
                TextButton({ show("post", parent.id) }) { Text(parent.title) }
            }
        }
        PostContent(post)
        PostActions(node)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            SmallAction(R.string.wp_prev, index > 0) { show("post", outline[index - 1].post.id) }
            Text("${index + 1} / ${outline.size}", style = MaterialTheme.typography.bodySmall)
            SmallAction(R.string.wp_next, index < outline.lastIndex) { show("post", outline[index + 1].post.id) }
        }
    }
}

@Composable
private fun ProjectView.PostActions(node: BoardItem) {
    val post = node.post
    var confirming by rememberSaveable(post.id, post.revision) { mutableStateOf(false) }
    if (confirming) {
        val children = state.board(post.taskId).filter { it.parentId == post.id }
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text(stringResource(if (children.isEmpty()) R.string.wp_delete else R.string.wp_move_children)) },
            text = {
                if (children.isEmpty()) Text(post.title) else LazyColumn {
                    items(children, key = { it.id }) { child ->
                        HubRow(Glyphs.Notes, child.title, stringResource(R.string.wp_parent)) {
                            confirming = false
                            show("editPost", child.id)
                        }
                    }
                }
            },
            confirmButton = {
                if (children.isEmpty()) SmallAction(R.string.delete) {
                    confirming = false
                    perform {
                        store.withdraw(USER, post.id, post.revision, false)
                        if (route.target == "post" && route.id == post.id) back()
                    }
                }
            },
            dismissButton = { SmallAction(R.string.cancel) { confirming = false } },
        )
    }
    if (post.kind == PostKind.HANDOFF) {
        val pending = post.mentions.count { it.state in setOf(
            DeliveryState.PENDING, DeliveryState.LIMITED, DeliveryState.APPROVED, DeliveryState.QUEUED,
            DeliveryState.APPROVAL, DeliveryState.PAUSED,
        ) }
        if (pending > 0) Text(stringResource(R.string.wp_cancel_pending, pending),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
        if (state.team(post.taskId).any { post.id in it.seen }) {
            Text(stringResource(R.string.wp_withdraw_notice), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        SmallAction(R.string.edit) { show("editPost", post.id) }
        when (post.kind) {
            PostKind.HANDOFF -> SmallAction(R.string.wp_processed) {
                perform { undoEnd(store.withdraw(USER, post.id, post.revision, true)) }
            }
            PostKind.GUIDE -> {
                SmallAction(R.string.wp_add_child) { show("write", post.taskId, "GUIDE/${post.id}") }
                SmallAction(R.string.wp_write_here) { show("write", post.taskId, "HANDOFF/${post.id}") }
            }
            PostKind.BRIEF -> SmallAction(R.string.wp_add_guide) { show("write", post.taskId, "GUIDE") }
        }
        TextButton({ confirming = true }) { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) }
    }
}

@Composable
private fun ProjectView.PostContent(post: ProjectPost, history: Boolean = false) {
    val members = state.team(post.taskId)
    val nav = LocalNavController.current
    val label = stringResource(R.string.wp_user)
    val author = if (post.authorId == USER) label else post.author
    val editor = if (post.editorId == USER) label else post.editor
    val meta = mutableListOf(author)
    if (post.authorId != USER && members.none { it.id == post.authorId }) meta += stringResource(R.string.wp_departed)
    if (post.revision > 1 && post.editorId != post.authorId) meta += stringResource(R.string.wp_edited, editor)
    meta += Instant.ofEpochMilli(post.updatedAt).toLocalDateTime()
    meta += "v${post.revision}"
    Text(meta.joinToString(" · "), Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    var visible by remember(post.id, post.revision) { mutableStateOf(false) }
    if (!history && visible && state.unread(post)) {
        val context = LocalContext.current
        LaunchedEffect(post.id, post.revision) {
            try {
                store.markSeen(post)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                Toast.makeText(context, R.string.work_error, Toast.LENGTH_SHORT).show()
            }
        }
    }
    SelectionContainer {
        Text(post.body, Modifier.padding(vertical = 6.dp).onGloballyPositioned { visible = it.boundsInWindow().height > 0f },
            style = MaterialTheme.typography.bodyLarge.copy(lineHeight = 26.sp))
    }
    post.mentions.forEach { mention ->
        val contact = members.find { it.id == mention.memberId }
        val name = if (history) mention.signature else contact?.signature ?: mention.signature
        val received = contact?.seen?.get(post.id)?.substringBefore(':') == post.revision.toString()
        val tool = !history && contact != null && mention.state != DeliveryState.LEFT && awaitingTool(contact)
        val status = when {
            history -> mention.state
            tool && mention.needsApproval -> DeliveryState.APPROVAL
            else -> mention.state
        }
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(Modifier.padding(vertical = 4.dp)) {
                Text("@$name", color = MaterialTheme.colorScheme.primary)
                val seen = if (received && status != DeliveryState.DELIVERED) " · " + stringResource(R.string.wp_received) else ""
                Text(status.label() + seen, style = MaterialTheme.typography.bodySmall)
            }
            if (!history && contact != null) {
                when (status) {
                    DeliveryState.APPROVAL -> SmallAction(R.string.wp_tool) { nav.navigate(Screen.Chat(contact.conversationId)) }
                    DeliveryState.PAUSED -> SmallAction(R.string.wp_open_chat) { nav.navigate(Screen.Chat(contact.conversationId)) }
                    DeliveryState.PENDING, DeliveryState.LIMITED, DeliveryState.FAILED -> {
                        Button(
                            onClick = { perform { store.approve(post.id, post.revision, contact.id) } },
                            shape = MaterialTheme.shapes.small, contentPadding = PaddingValues(12.dp, 6.dp),
                        ) {
                            Text(if (status == DeliveryState.FAILED) stringResource(R.string.wp_retry)
                                else stringResource(R.string.wp_wake, name))
                        }
                    }
                    DeliveryState.LEFT, DeliveryState.RESTORED, DeliveryState.AWAKE,
                    DeliveryState.DELIVERED, DeliveryState.APPROVED, DeliveryState.QUEUED -> Unit
                }
            }
        }
    }
    post.reference?.let { ref ->
        val vault by koinInject<WorkVault>().state.collectAsStateWithLifecycle()
        val entry = vault.entries.find { it.id == ref.entryId && vault.visible(it) }
        val version = if (ref.versionId == null) entry?.versions?.lastOrNull() else entry?.versions?.find { it.id == ref.versionId }
        if (entry == null || version == null) Text(stringResource(R.string.wp_unavailable))
        else {
            val hint = if (ref.versionId == null) {
                stringResource(R.string.wp_latest) + " · " + version.projectLabel() +
                    if (ref.linkedVersionId != null && ref.linkedVersionId != version.id) " · " + stringResource(R.string.wp_updated) else ""
            } else version.projectLabel()
            HubRow(Glyphs.Document, entry.name, hint) {
                open(Screen.Work("vault", target = "entry", id = ref.entryId, extra = ref.versionId))
            }
        }
    }
}

@Composable
internal fun ProjectView.BoardHistory(task: ProjectTask) {
    val context = LocalContext.current
    val rows = state.history.filter { it.post.taskId == task.id }
    var expanded by rememberSaveable { mutableStateOf(route.extra) }
    val list = rememberLazyListState(rows.indexOfFirst { it.id == expanded }.coerceAtLeast(0))
    WorkHeading(stringResource(R.string.hub_history), task.name)
    LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(14.dp, 6.dp)) {
        if (rows.isEmpty()) item { Text(stringResource(R.string.wp_empty_history)) }
        items(rows, key = { it.id }) { h ->
            HubRow(Glyphs.Notes, "${h.post.title} · v${h.post.revision}",
                h.by.ifBlank { stringResource(R.string.wp_user) } + " · " + Instant.ofEpochMilli(h.time).toLocalDateTime()) {
                expanded = h.id.takeIf { it != expanded }
            }
            if (expanded == h.id) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PostContent(h.post, history = true)
                val revision = state.posts.first { it.id == h.post.id }.revision
                SmallAction(R.string.wp_restore) { perform {
                    store.restore(h, revision)
                    Toast.makeText(context, R.string.wp_restored, Toast.LENGTH_SHORT).show()
                    show("post", h.post.id)
                } }
            }
        }
    }
}
