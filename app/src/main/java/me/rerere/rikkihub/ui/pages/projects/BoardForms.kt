package me.rerere.rikkihub.ui.pages.projects

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.ui.pages.work.LocalWorkActive
import me.rerere.rikkihub.ui.pages.work.LocalWorkLeaveGuard
import me.rerere.rikkihub.ui.pages.work.WorkHeading
import me.rerere.rikkihub.data.projects.*
import me.rerere.rikkihub.data.vault.WorkVault
import org.koin.compose.koinInject

@Composable
internal fun ProjectView.PostForm(task: ProjectTask, existing: ProjectPost?) {
    val forward = route.extra == "FORWARD"
    val kind = existing?.kind ?: if (forward) PostKind.HANDOFF else PostKind.valueOf(requireNotNull(route.extra).substringBefore('/'))
    val destinations = state.tasks.filter { it.id != task.id }
    var destination by rememberSaveable { mutableStateOf(if (forward) null else task.id) }
    val target = state.tasks.firstOrNull { it.id == destination }
    val team = target?.let { state.team(it.id) }.orEmpty()
    val guides = target?.let { state.outline(it.id) }.orEmpty().filter { it.post.kind == PostKind.GUIDE &&
        it.post.id != existing?.id && it.parents.none { p -> p.id == existing?.id } }
    val initialParent = existing?.parentId ?: route.extra?.substringAfter('/', "")?.ifBlank { null }
    var parent by rememberSaveable { mutableStateOf(initialParent) }
    var title by rememberSaveable { mutableStateOf(existing?.title) }
    var body by rememberSaveable { mutableStateOf(existing?.body.orEmpty()) }
    val heading = title ?: if (kind == PostKind.HANDOFF) {
        val start = body.trimStart().take(33)
        val end = start.indices.firstOrNull { i ->
            start[i] in "\r\n。！？!?" || start[i] == '.' && start.getOrNull(i + 1)?.isWhitespace() != false
        } ?: start.length
        val sentence = start.take(end).ifBlank { start }
        val cut = if (sentence.length > 32) sentence.lastIndexOf(' ', 32).takeIf { it >= 16 } ?: 32 else sentence.length
        sentence.take(if (sentence.getOrNull(cut - 1)?.isHighSurrogate() == true) cut - 1 else cut).trim()
    } else ""
    var revision by rememberSaveable { mutableStateOf(existing?.revision) }
    val initialRecipients = existing?.mentions.orEmpty().filterNot {
        it.state == DeliveryState.LEFT || it.state == DeliveryState.RESTORED
    }.map { it.memberId }
    var recipients by rememberSaveable { mutableStateOf(initialRecipients) }
    val vault = koinInject<WorkVault>()
    val library by vault.state.collectAsStateWithLifecycle()
    val entries = library.entries.filter { !it.folder && library.visible(it) && it.versions.isNotEmpty() }
    var file by rememberSaveable { mutableStateOf(existing?.reference?.entryId) }
    val entry = entries.find { it.id == file }
    var version by rememberSaveable { mutableStateOf(existing?.reference?.versionId) }
    var choosing by rememberSaveable { mutableStateOf(false) }
    val conflict = revision != existing?.revision
    val saved = FormBack(
        body != existing?.body.orEmpty() || title != existing?.title || recipients != initialRecipients ||
            file != existing?.reference?.entryId || version != existing?.reference?.versionId || parent != initialParent,
    )
    val context = LocalContext.current
    val guard = LocalWorkLeaveGuard.current
    val active = LocalWorkActive.current
    val selected = team.filter { it.id in recipients }
    val label = when (kind) {
        PostKind.BRIEF -> R.string.wp_brief_title
        PostKind.GUIDE -> R.string.wp_guide
        PostKind.HANDOFF -> R.string.wp_write
    }
    WorkHeading(stringResource(if (forward) R.string.wp_forward else label), target?.name, search = false)
    fun changeBody(text: String) {
        val old = body
        body = text
        val ids = recipients.toMutableSet()
        for (member in team) {
            val was = store.mentions(old, member.signature)
            val typed = store.mentions(text, member.signature)
            val oldAddress = existing != null && member.id !in initialRecipients && store.mentions(existing.body, member.signature)
            if (typed && !was && !oldAddress) ids.add(member.id)
            if (!typed && was) ids.remove(member.id)
        }
        recipients = ids.toList()
    }
    ProjectForm {
        if (forward) {
            ProjectPicker(R.string.wp_join_to, destinations.map { d ->
                d.id to "${state.projects.first { it.id == d.projectId }.name} › ${d.name}"
            }, destination) { dest ->
                destination = dest
                parent = null
                recipients = state.team(checkNotNull(dest)).filter { store.mentions(body, it.signature) }.map { it.id }
            }
            if (target == null) return@ProjectForm
        }
        if (kind == PostKind.HANDOFF) ProjectField(R.string.wp_body, body, 4, onChange = ::changeBody)
        ProjectField(R.string.wp_title, heading) { title = it }
        if (kind != PostKind.HANDOFF) ProjectField(R.string.wp_body, body, 5, onChange = ::changeBody)
        if (team.isNotEmpty()) {
            SmallAction(R.string.wp_mentions) { choosing = !choosing }
            if (choosing) team.forEach { member ->
                ProjectToggle("@${member.signature}", member.id in recipients) { checked ->
                    if (checked) recipients = recipients + member.id
                    else {
                        recipients = recipients - member.id
                        body = store.unmention(body, member.signature)
                    }
                }
            }
        }
        if (selected.isNotEmpty() && target != null) {
            Text(stringResource(R.string.wp_visibility), style = MaterialTheme.typography.bodySmall)
            for (member in selected) key(member.id) {
                val plan by produceState<DeliveryState?>(null, state, member) {
                    value = store.plannedDelivery(state, target, member, USER)
                }
                val readable by produceState(true, file, library, member.id) {
                    value = file?.let { vault.readable(member.conversationId, it) } ?: true
                }
                val hint = when (val status = plan) {
                    DeliveryState.APPROVED -> stringResource(R.string.wp_auto_start)
                    null -> ""
                    else -> status.label()
                }
                Text("@${member.signature} · $hint", color = MaterialTheme.colorScheme.primary)
                if (!readable && entry != null) {
                    Text(stringResource(R.string.wp_no_file, member.signature), style = MaterialTheme.typography.bodySmall)
                    SmallAction(R.string.vault_permissions) {
                        // This round trip keeps the form and its saved selection on the project stack.
                        if (active) guard.beforeLeave = null
                        open(Screen.Work("vault", target = "permissions", id = entry.id))
                    }
                }
            }
        }
        val left = existing?.mentions.orEmpty().filter { it.state == DeliveryState.LEFT }
        for (mention in left) Text("@${mention.signature} · ${stringResource(R.string.wp_left)}",
            color = MaterialTheme.colorScheme.tertiary)
        val departed = selected.size != recipients.size
        if (departed) SmallAction(R.string.wp_left) { recipients = selected.map { it.id } }
        if (entries.isNotEmpty() || file != null) {
            ProjectPicker(R.string.wp_link, listOf(null to stringResource(R.string.wp_none)) +
                entries.map { it.id to library.path(it.id) }, file) { id ->
                file = id
                version = entries.firstOrNull { it.id == id }?.versions?.lastOrNull()?.id
            }
            if (entry != null) ProjectPicker(
                R.string.wp_version,
                listOf(null to stringResource(R.string.wp_latest)) +
                    entry.versions.asReversed().map { it.id to "${it.projectLabel()} ${it.label}" },
                version,
            ) { version = it }
        }
        if (kind != PostKind.BRIEF && (guides.isNotEmpty() || parent != null)) {
            val first = stringResource(if (kind == PostKind.GUIDE) R.string.wp_top else R.string.wp_unfiled)
            ProjectPicker(
                R.string.wp_parent,
                listOf(null to first) + guides.map { it.post.id to "${it.number}  ${it.post.title}" }, parent,
            ) { parent = it }
        }
        if (existing?.active == false) {
            Text(stringResource(R.string.wp_unavailable), color = MaterialTheme.colorScheme.error)
        } else if (conflict && existing != null) {
            Text(stringResource(R.string.wp_conflict, existing.revision), color = MaterialTheme.colorScheme.error)
            Text(existing.title, style = MaterialTheme.typography.titleSmall)
            Text(existing.body)
            SmallAction(R.string.wp_reviewed) { revision = existing.revision }
        }
        Button(onClick = {
            perform {
                val result = store.savePost(
                    USER, checkNotNull(target).id, existing?.id, revision, kind, heading.trim(), body.trim(), parent,
                    recipients.toSet(), file?.let { ProjectReference(it, version) },
                    expectedNames = selected.associate { it.id to it.signature },
                )
                if (result.mentions.isEmpty() && kind == PostKind.HANDOFF) {
                    Toast.makeText(context, R.string.wp_published, Toast.LENGTH_SHORT).show()
                }
                saved()
            }
        }, enabled = heading.isNotBlank() && body.isNotBlank() && !conflict && !departed && existing?.active != false,
            modifier = Modifier.testTag("project_post_save")) {
            Text(when {
                forward -> stringResource(R.string.wp_publish_to, target?.name.orEmpty())
                existing != null -> stringResource(R.string.wp_save)
                kind == PostKind.HANDOFF -> stringResource(R.string.wp_publish)
                else -> stringResource(R.string.wp_save)
            })
        }
    }
}

@Composable
private fun WakePolicy.label() = stringResource(when (this) {
    WakePolicy.INHERIT -> R.string.wp_inherit
    WakePolicy.MANUAL -> R.string.wp_manual
    WakePolicy.AUTO -> R.string.wp_auto
    WakePolicy.ALLOW_LIST -> R.string.wp_sources
})

@Composable
internal fun ProjectView.RulesForm(task: ProjectTask) {
    var policy by rememberSaveable { mutableStateOf(task.policy) }
    var pause by rememberSaveable { mutableStateOf(task.pauseAuto) }
    var limit by rememberSaveable { mutableStateOf(task.wakeLimit.toString()) }
    var budget by rememberSaveable { mutableStateOf(task.budget?.toString().orEmpty()) }
    var members by rememberSaveable(stateSaver = draftSaver<List<ProjectMember>>()) { mutableStateOf(state.team(task.id)) }
    val others = state.tasks.filter { it.projectId == task.projectId && it.id != task.id }
    val default = if (state.defaultAuto) WakePolicy.AUTO else WakePolicy.MANUAL
    val inherited = if (policy == WakePolicy.INHERIT) default else policy
    val policies = WakePolicy.entries.map { it to if (it == WakePolicy.INHERIT)
        stringResource(R.string.wp_inherit, default.label()) else it.label() }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    WorkHeading(stringResource(R.string.wp_rules), task.name, search = false)
    val saved = FormBack(policy != task.policy || pause != task.pauseAuto || limit != task.wakeLimit.toString() ||
        budget != task.budget?.toString().orEmpty() || members != state.team(task.id))
    ProjectForm {
        ProjectPicker(R.string.wp_task_policy, policies.filter { it.first != WakePolicy.ALLOW_LIST }, policy) { policy = it }
        ProjectToggle(stringResource(R.string.wp_pause_auto), pause) { pause = it }
        ProjectField(R.string.wp_limit, limit, number = true) { limit = it }
        ProjectField(R.string.wp_budget, budget, number = true) { budget = it }
        Text(stringResource(R.string.wp_rules_help), style = MaterialTheme.typography.bodySmall)
        members.forEachIndexed { index, member ->
            fun update(next: ProjectMember) {
                members = members.toMutableList().apply { this[index] = next }
            }
            ProjectHeader(member.signature) {
                SmallAction(if (editing == member.id) R.string.wp_collapse else R.string.settings) {
                    editing = member.id.takeIf { it != editing }
                }
            }
            if (editing == member.id) {
                ProjectToggle(stringResource(R.string.wp_maintain), member.maintain) { update(member.copy(maintain = it)) }
                val choices = policies.filter { it.first != WakePolicy.AUTO }.map { (value, title) ->
                    value to if (value == WakePolicy.INHERIT) stringResource(R.string.wp_inherit_task, inherited.label()) else title
                }
                ProjectPicker(R.string.wp_member_policy, choices, member.policy) {
                    update(member.copy(policy = it))
                }
                if (member.policy == WakePolicy.ALLOW_LIST) {
                    val sources = listOf(USER to stringResource(R.string.wp_user)) + members.filter { it.id != member.id }.map { it.id to it.signature }
                    sources.forEach { (id, name) ->
                        ProjectToggle(stringResource(R.string.wp_allow_from, name, member.signature), id in member.allowedSources) {
                            update(member.copy(allowedSources = if (it) member.allowedSources + id else member.allowedSources - id))
                        }
                    }
                }
                others.forEach { dest ->
                    ProjectToggle(stringResource(R.string.wp_send_to, dest.name), dest.id in member.sendTo) {
                        update(member.copy(sendTo = if (it) member.sendTo + dest.id else member.sendTo - dest.id))
                    }
                }
            }
        }
        Button(onClick = {
            val updated = task.copy(policy = policy, pauseAuto = pause, budget = budget.toIntOrNull(), wakeLimit = limit.toInt())
            perform { store.saveRules(updated, members); saved() }
        }, enabled = (limit.toIntOrNull() ?: 0) > 0 && (budget.isBlank() || (budget.toIntOrNull() ?: 0) > 0)) {
            Text(stringResource(R.string.wp_save))
        }
    }
}
