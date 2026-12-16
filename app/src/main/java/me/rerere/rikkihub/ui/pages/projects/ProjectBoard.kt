package me.rerere.rikkihub.ui.pages.projects

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.BookOpen01
import me.rerere.hugeicons.stroke.Message01
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.projects.*
import me.rerere.rikkihub.data.vault.WorkVault
import me.rerere.rikkihub.ui.pages.work.HubRow
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.utils.toLocalDateTime
import org.koin.compose.koinInject

@Composable
private fun PostKind.label() = stringResource(when (this) {
    PostKind.BRIEF -> R.string.wp_brief_title
    PostKind.GUIDE -> R.string.wp_guide
    PostKind.HANDOFF -> R.string.wp_handoff
})

@Composable
private fun DeliveryState.label() = stringResource(when (this) {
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
})

@Composable
private fun BoardAction(text: Int, primary: Boolean = false, onClick: () -> Unit) {
    if (primary) {
        Button(onClick, shape = MaterialTheme.shapes.small, contentPadding = PaddingValues(12.dp, 6.dp)) {
            Text(stringResource(text))
        }
    } else SmallAction(text, onClick = onClick)
}

@Composable
internal fun ProjectView.ProjectDirectory(project: WorkProject) {
    val tasks = state.tasks.filter { it.projectId == project.id }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp, 6.dp)) {
        item {
            ProjectHeader(project.name) { SmallAction(R.string.wp_new_task) { show("newTask", project.id) } }
            if (tasks.isEmpty()) Text(stringResource(R.string.wp_no_entries), style = MaterialTheme.typography.bodySmall)
        }
        items(tasks, key = { it.id }) { task ->
            HubRow(Glyphs.Work, task.name, trailing = { GlyphIcon(Glyphs.Forward, null, size = 14.dp) }) {
                show("board", task.id)
            }
            Directory(task, overview = true)
        }
    }
}

@Composable
internal fun ProjectView.TaskBoard(task: ProjectTask) {
    val project = state.projects.first { it.id == task.projectId }
    val team = state.team(task.id)
    val modelView = route.target == "read"
    val main = MaterialTheme.colorScheme.primary
    var reader by rememberSaveable { mutableStateOf(route.extra ?: team.firstOrNull()?.id) }
    val actor = team.firstOrNull { it.id == reader }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp, 4.dp)) {
        ProjectHeader(stringResource(if (modelView) R.string.wp_reader else R.string.wp_directory)) {
            if (!modelView) {
                SmallAction(R.string.wp_project_directory) { show("books", project.id) }
                IconButton({ show("settings", task.id) }) { GlyphIcon(Glyphs.Settings, stringResource(R.string.settings)) }
            }
        }
        Text("${project.name} › ${task.name}", style = MaterialTheme.typography.labelMedium, color = main,
            modifier = Modifier.clickable { show("task", task.id) }.padding(vertical = 6.dp))
        if (modelView) {
            ProjectPicker(R.string.wp_signature, team.map { it.id to it.signature }, reader) { reader = it }
            Text(stringResource(R.string.wp_reader_info), style = MaterialTheme.typography.bodySmall)
            if (actor != null) key(actor.id) { Directory(task, actor = actor) }
            else Text(stringResource(R.string.wp_unavailable))
            return@Column
        }
        Directory(task)
        task.budget?.let { cap ->
            Text(stringResource(R.string.wp_budget_note, cap), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            BoardAction(R.string.wp_add_guide) { show("write", task.id, "GUIDE") }
            BoardAction(R.string.wp_write, true) { show("write", task.id, "HANDOFF") }
            if (state.tasks.any { it.id != task.id }) BoardAction(R.string.wp_forward) { show("write", task.id, "FORWARD") }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            SmallAction(R.string.hub_history) { show("history", task.id) }
            if (team.isNotEmpty()) SmallAction(R.string.wp_reader) { show("read", task.id) }
        }
    }
}

@Composable
private fun ProjectView.Directory(task: ProjectTask, overview: Boolean = false, actor: ProjectMember? = null) {
    val outline = remember(state.posts, task.id) { state.outline(task.id) }
    var folded by rememberSaveable { mutableStateOf(listOf<String>()) }
    var sorting by rememberSaveable { mutableStateOf(false) }
    var marked by rememberSaveable { mutableStateOf(listOf<String>()) }
    var reading by rememberSaveable { mutableStateOf(false) }
    var last by rememberSaveable { mutableStateOf<String?>(null) }
    val currentId = if (current.target == "post") current.id else last
    val selected = outline.firstOrNull { it.post.id == currentId }
    val hidden = outline.filter { n -> n.parents.any { it.id in folded } }.mapTo(hashSetOf()) { it.post.id }
    val palette = MaterialTheme.colorScheme
    if (!overview) {
        val guides = outline.count { it.post.kind == PostKind.GUIDE }
        val count = outline.count { it.post.kind == PostKind.HANDOFF }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.wp_counts, guides, count), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            if (outline.size > 1 && actor == null) SmallAction(if (sorting) R.string.wp_finish else R.string.wp_sort) {
                sorting = !sorting
                folded = emptyList()
            }
            if (outline.any { it.childCount > 0 }) SmallAction(if (folded.isEmpty()) R.string.wp_collapse else R.string.wp_expand) {
                folded = if (folded.isEmpty()) outline.filter { it.childCount > 0 }.map { it.post.id } else emptyList()
            }
        }
        if (outline.none { it.post.kind == PostKind.BRIEF } && actor == null) {
            SmallAction(R.string.wp_write_brief) { show("write", task.id, "BRIEF") }
        }
    }
    if (outline.isEmpty()) Text(stringResource(R.string.wp_no_entries), style = MaterialTheme.typography.bodySmall)
    val unfiled = outline.firstOrNull { it.unfiled }
    outline.forEach { node ->
        if (node.post.id in hidden) return@forEach
        if (node == unfiled) Text(stringResource(R.string.wp_unfiled), Modifier.padding(top = 8.dp),
            style = MaterialTheme.typography.labelLarge, color = palette.onSurfaceVariant)
        val p = node.post
        val isCurrent = if (actor != null) p.id in marked else selected == node
        val isBrief = p.kind == PostKind.BRIEF
        val isGuide = p.kind != PostKind.HANDOFF
        val foldedParent = p.id in folded && selected?.parents?.any { it.id == p.id } == true
        val tint = when {
            isCurrent -> palette.primaryContainer
            isBrief || foldedParent -> palette.surfaceContainerHigh
            else -> Color.Transparent
        }
        val ink = if (isCurrent) palette.onPrimaryContainer else palette.onSurface
        val accent = if (isCurrent) ink else palette.primary
        fun activate() {
            if (actor == null) {
                last = p.id
                show("post", p.id)
            } else {
                marked = if (isCurrent) marked - p.id else marked + p.id
                reading = false
            }
        }
        key(p.id) {
            Row(
                Modifier.padding(start = (node.parents.size.coerceAtMost(5) * 16).dp, top = if (node.parents.isEmpty()) 3.dp else 0.dp)
                    .fillMaxWidth().clip(MaterialTheme.shapes.small).background(tint)
                    .heightIn(min = if (isBrief) 39.dp else 35.dp)
                    .semantics { this.selected = isCurrent },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (node.childCount > 0) {
                    val closed = p.id in folded
                    Box(Modifier.size(32.dp, 35.dp).clickable {
                        folded = if (closed) folded - p.id else folded + p.id
                    }, contentAlignment = Alignment.Center) {
                        Icon(if (closed) HugeIcons.ArrowRight01 else HugeIcons.ArrowDown01,
                            stringResource(if (closed) R.string.wp_expand else R.string.wp_collapse),
                            Modifier.size(15.dp), tint = accent)
                    }
                }
                Row(
                    Modifier.weight(1f).heightIn(min = 35.dp).testTag("project_post_${p.id}")
                        .clickable(enabled = !sorting, onClick = ::activate).padding(end = 6.dp, top = 5.dp, bottom = 5.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (actor != null) Checkbox(isCurrent, null, modifier = Modifier.padding(start = 3.dp).size(17.dp))
                    if (node.childCount == 0 && actor == null) {
                        Box(Modifier.width(24.dp), contentAlignment = Alignment.Center) {
                            when {
                                isCurrent -> Icon(HugeIcons.Tick01, null, Modifier.size(16.dp), tint = accent)
                                isGuide -> Icon(HugeIcons.BookOpen01, null, Modifier.size(15.dp), tint = accent)
                                else -> Icon(HugeIcons.Message01, null, Modifier.size(14.dp), tint = palette.onSurfaceVariant)
                            }
                        }
                    }
                    Text(if (isBrief) p.kind.label() else node.number, fontSize = 12.sp,
                        color = if (isGuide || isCurrent) accent else palette.onSurfaceVariant)
                    Text(p.title, Modifier.weight(1f), color = ink,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontWeight = if (isGuide || isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                            fontSize = if (isGuide) 14.sp else 13.sp, lineHeight = 18.sp,
                        ))
                    val wait = p.mentions.any { it.needsApproval }
                    val left = p.mentions.any { it.state == DeliveryState.LEFT }
                    val hint = when {
                        actor != null && actor.seen[p.id]?.substringBefore(':') == p.revision.toString() -> stringResource(R.string.wp_received)
                        actor != null && p.mentions.any { it.memberId == actor.id } -> "@${actor.signature}"
                        actor != null -> ""
                        wait -> stringResource(R.string.wp_needs_approval)
                        left -> stringResource(R.string.wp_not_sent)
                        p.id in folded -> node.childCount.toString()
                        !isGuide -> p.author.ifBlank { stringResource(R.string.wp_user) }
                        else -> ""
                    }
                    if (!sorting && hint.isNotEmpty()) Text(hint, Modifier.widthIn(max = 70.dp), fontSize = 11.sp,
                        maxLines = 2, color = if (left || wait) palette.tertiary else palette.onSurfaceVariant)
                }
                if (sorting && !isBrief) {
                    val peers = outline.filter { it.post.parentId == p.parentId && it.unfiled == node.unfiled && it.post.kind != PostKind.BRIEF }
                    if (peers.size > 1) {
                        for (direction in listOf(-1, 1)) {
                            val enabled = peers.indexOf(node) + direction in peers.indices
                            Icon(
                                if (direction < 0) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                                stringResource(if (direction < 0) R.string.wp_up else R.string.wp_down),
                                Modifier.size(32.dp).clickable(enabled = enabled) {
                                    perform { store.reorder(p.id, direction) }
                                }.padding(7.dp), tint = accent.copy(alpha = if (enabled) 1f else .2f),
                            )
                        }
                    }
                }
            }
        }
    }
    if (actor != null) {
        val picked = outline.filter { it.post.id in marked }
        Button(onClick = { reading = true }, enabled = picked.isNotEmpty()) {
            Text(stringResource(R.string.wp_read, picked.size))
        }
        if (reading) picked.forEach {
            Text((it.parents + it.post).joinToString(" › ") { p -> p.title }, style = MaterialTheme.typography.titleSmall)
            val projection = me.rerere.rikkihub.service.ContextJournal.policy(kotlin.uuid.Uuid.parse(actor.conversationId))
                .applyTemporary("board/${it.post.id}", it.post.body)
            Text(projection.ifBlank { stringResource(R.string.wp_excluded) },
                Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
internal fun ProjectView.PostPage(post: ProjectPost) {
    val task = state.task(post.taskId)
    val outline = state.outline(task.id)
    val node = outline.firstOrNull { it.post.id == post.id }
    val index = outline.indexOf(node)
    val parent = outline.firstOrNull { it.post.kind == PostKind.BRIEF }
    var remove by rememberSaveable { mutableStateOf(false) }
    if (remove) AlertDialog(
        onDismissRequest = { remove = false }, title = { Text(stringResource(R.string.wp_delete)) },
        text = { Text(post.title) },
        confirmButton = { SmallAction(R.string.delete) {
            perform { store.withdraw(USER, post.id, post.revision, false); back() }
        } },
        dismissButton = { SmallAction(R.string.cancel) { remove = false } },
    )
    ProjectForm {
        ProjectHeader(post.kind.label()) { SmallAction(R.string.wp_directory) { show("board", task.id) } }
        if (node == null) {
            Text(stringResource(R.string.wp_unavailable))
            SmallAction(R.string.hub_history) { show("history", task.id) }
            return@ProjectForm
        }
        val steps = if (node.unfiled || post.kind == PostKind.BRIEF) emptyList() else listOfNotNull(parent?.post) + node.parents
        val color = MaterialTheme.colorScheme.primary
        Column {
            Text(task.name, Modifier.clickable { show("task", task.id) }.padding(vertical = 5.dp),
                style = MaterialTheme.typography.labelMedium, color = color)
            for (step in steps) {
                Text("› " + if (step.kind == PostKind.BRIEF) step.kind.label() else step.title,
                    Modifier.clickable { show("post", step.id) }.padding(vertical = 5.dp),
                    style = MaterialTheme.typography.labelMedium, color = color)
            }
        }
        PostContent(post, node.number)
        Row(verticalAlignment = Alignment.CenterVertically) {
            SmallAction(R.string.edit) { show("editPost", post.id) }
            if (post.kind == PostKind.HANDOFF) SmallAction(R.string.wp_processed) {
                perform { store.withdraw(USER, post.id, post.revision, true); back() }
            }
            Spacer(Modifier.weight(1f))
            SmallAction(R.string.delete, node.childCount == 0) { remove = true }
        }
        if (node.childCount > 0) Text(stringResource(R.string.wp_move_children), style = MaterialTheme.typography.bodySmall)
        if (post.kind != PostKind.HANDOFF) {
            val children = outline.filter { if (post.kind == PostKind.BRIEF) it.parents.isEmpty() && it.post.kind == PostKind.GUIDE else it.post.parentId == post.id }
            for (child in children) Text(
                "${child.number}  ${child.post.title}", Modifier.fillMaxWidth().clickable { show("post", child.post.id) }.padding(vertical = 6.dp),
                color = color, style = MaterialTheme.typography.bodyMedium,
            )
            Row {
                SmallAction(if (post.kind == PostKind.BRIEF) R.string.wp_add_guide else R.string.wp_add_child) {
                    show("write", task.id, if (post.kind == PostKind.BRIEF) "GUIDE" else "GUIDE/${post.id}")
                }
                if (post.kind == PostKind.GUIDE) SmallAction(R.string.wp_write) { show("write", task.id, "HANDOFF/${post.id}") }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            SmallAction(R.string.wp_prev, index > 0) { show("post", outline[index - 1].post.id) }
            Text("${index + 1} / ${outline.size}", style = MaterialTheme.typography.bodySmall)
            SmallAction(R.string.wp_next, index < outline.lastIndex) { show("post", outline[index + 1].post.id) }
        }
    }
}

@Composable
private fun ProjectView.PostContent(post: ProjectPost, number: String = "", history: Boolean = false) {
    val vault by koinInject<WorkVault>().state.collectAsStateWithLifecycle()
    val members = state.team(post.taskId)
    val label = stringResource(R.string.wp_user)
    val author = if (post.authorId == USER) label else post.author
    val editor = if (post.editorId == USER) label else post.editor
    val departed = post.authorId != USER && members.none { it.id == post.authorId }
    Text(listOf(number, post.title).filter { it.isNotEmpty() }.joinToString("  "), style = MaterialTheme.typography.titleLarge)
    val meta = mutableListOf(author)
    if (departed) meta += stringResource(R.string.wp_departed)
    if (post.revision > 1) meta += stringResource(R.string.wp_edited, editor)
    meta += Instant.ofEpochMilli(post.updatedAt).toLocalDateTime()
    meta += "v${post.revision}"
    Text(meta.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    SelectionContainer { Text(post.body, style = MaterialTheme.typography.bodyLarge.copy(lineHeight = 26.sp)) }
    if (!history) post.mentions.forEach { mention ->
        val contact = members.find { it.id == mention.memberId }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("@${contact?.signature ?: mention.signature}", color = MaterialTheme.colorScheme.primary)
                val received = contact?.seen?.get(post.id)?.substringBefore(':') == post.revision.toString()
                val seen = if (received && mention.state != DeliveryState.DELIVERED) " · " + stringResource(R.string.wp_received) else ""
                Text(mention.state.label() + seen, style = MaterialTheme.typography.bodySmall)
            }
            if (contact != null && mention.state in setOf(DeliveryState.PENDING, DeliveryState.LIMITED, DeliveryState.PAUSED,
                DeliveryState.APPROVAL, DeliveryState.FAILED)
            ) {
                BoardAction(R.string.wp_wake, true) { perform { store.approve(post.id, post.revision, contact.id) } }
            }
        }
    }
    post.reference?.let { ref ->
        val entry = vault.entries.find { it.id == ref.entryId && vault.visible(it) }
        val index = entry?.versions?.indexOfFirst { it.id == ref.versionId } ?: -1
        if (entry == null || ref.versionId != null && index < 0) Text(stringResource(R.string.wp_unavailable))
        else {
            val latest = entry.versions.lastOrNull()
            val updated = ref.linkedVersionId != null && ref.linkedVersionId != latest?.id
            val label = if (ref.versionId == null) {
                stringResource(R.string.wp_latest) + " · v${entry.versions.size}" +
                    if (updated) " · " + stringResource(R.string.wp_updated) else ""
            } else "v${index + 1}"
            HubRow(Glyphs.File, entry.name, label) {
                open(Screen.Work("vault", target = "entry", id = ref.entryId, extra = ref.versionId))
            }
        }
    }
}

@Composable
internal fun ProjectView.BoardHistory(task: ProjectTask) {
    val rows = state.history.filter { it.post.taskId == task.id }
    var expanded by rememberSaveable { mutableStateOf(route.extra) }
    val list = rememberLazyListState(rows.indexOfFirst { it.id == expanded } + 1)
    LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(14.dp, 6.dp)) {
        item { ProjectHeader(stringResource(R.string.hub_history)) }
        if (rows.isEmpty()) item { Text(stringResource(R.string.wp_empty_history)) }
        items(rows, key = { it.id }) { h ->
            HubRow(Glyphs.Notes, "${h.post.title} · v${h.post.revision}",
                h.by.ifBlank { stringResource(R.string.wp_user) } + " · " + Instant.ofEpochMilli(h.time).toLocalDateTime()) {
                expanded = h.id.takeIf { it != expanded }
            }
            if (expanded == h.id) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PostContent(h.post, history = true)
                SmallAction(R.string.wp_restore) { perform { store.restore(h); show("post", h.post.id) } }
            }
        }
    }
}
