package me.rerere.rikkihub.ui.pages.projects

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.projects.*
import me.rerere.rikkihub.data.vault.WorkVault
import org.koin.compose.koinInject

@Composable
internal fun ProjectView.PostForm(task: ProjectTask, existing: ProjectPost?) {
    val forward = route.extra == "FORWARD"
    val kind = existing?.kind ?: if (forward) PostKind.HANDOFF else PostKind.valueOf(requireNotNull(route.extra).substringBefore('/'))
    val destinations = state.tasks.filter { it.id != task.id }
    var destination by rememberSaveable { mutableStateOf(if (forward) destinations.firstOrNull()?.id else task.id) }
    val target = state.tasks.firstOrNull { it.id == destination } ?: return
    val outline = state.outline(target.id)
    val guides = outline.filter { it.post.kind == PostKind.GUIDE && it.post.id != existing?.id &&
        it.parents.none { p -> p.id == existing?.id } }
    var parent by rememberSaveable { mutableStateOf(existing?.parentId ?: route.extra?.substringAfter('/', "")?.ifBlank { null }) }
    var title by rememberSaveable { mutableStateOf(existing?.title.orEmpty()) }
    var body by rememberSaveable { mutableStateOf(existing?.body.orEmpty()) }
    var revision by rememberSaveable { mutableStateOf(existing?.revision) }
    var recipients by rememberSaveable { mutableStateOf(existing?.mentions.orEmpty().filter { it.state != DeliveryState.LEFT }.map { it.memberId }) }
    val vault by koinInject<WorkVault>().state.collectAsStateWithLifecycle()
    val entries = vault.entries.filter { !it.folder && vault.visible(it) && it.versions.isNotEmpty() }
    var file by rememberSaveable { mutableStateOf(existing?.reference?.entryId) }
    val entry = entries.find { it.id == file }
    var version by rememberSaveable { mutableStateOf(existing?.reference?.versionId) }
    val conflict = revision != existing?.revision
    ProjectForm {
        val label = when (kind) {
            PostKind.BRIEF -> R.string.wp_brief_title
            PostKind.GUIDE -> R.string.wp_guide
            PostKind.HANDOFF -> R.string.wp_handoff
        }
        ProjectHeader(stringResource(label))
        if (forward) {
            ProjectPicker(R.string.wp_forward, destinations.map { d ->
                d.id to "${state.projects.first { it.id == d.projectId }.name} › ${d.name}"
            }, destination) { dest -> destination = dest; parent = null; recipients = emptyList() }
        } else Text(task.name, style = MaterialTheme.typography.labelMedium)
        if (kind != PostKind.BRIEF) {
            val first = stringResource(if (kind == PostKind.GUIDE) R.string.wp_top else R.string.wp_unfiled)
            ProjectPicker(
                R.string.wp_parent,
                listOf(null to first) + guides.map { it.post.id to "${it.number}  ${it.post.title}" }, parent,
            ) { parent = it }
        }
        ProjectField(R.string.wp_title, title) { title = it }
        ProjectField(R.string.wp_body, body, 5) { body = it }
        val team = state.team(target.id)
        if (team.isNotEmpty()) {
            Text(stringResource(R.string.wp_mentions), style = MaterialTheme.typography.labelLarge)
            for (member in team) {
                ProjectToggle("@${member.signature}", member.id in recipients) {
                    recipients = if (it) recipients + member.id else recipients - member.id
                }
            }
            existing?.mentions?.filter { it.state == DeliveryState.LEFT }?.forEach {
                Text("@${it.signature} · ${stringResource(R.string.wp_left)}", color = MaterialTheme.colorScheme.tertiary)
            }
        }
        if (entries.isNotEmpty() || file != null) {
            ProjectPicker(R.string.wp_link, listOf(null to stringResource(R.string.wp_none)) +
                entries.map { it.id to vault.path(it.id) }, file) { id ->
                file = id
                version = entries.firstOrNull { it.id == id }?.versions?.lastOrNull()?.id
            }
            if (entry != null) ProjectPicker(
                R.string.wp_version,
                listOf(null to stringResource(R.string.wp_latest)) + entry.versions.mapIndexed { i, v -> v.id to "v${i + 1} ${v.label}" }.reversed(),
                version,
            ) { version = it }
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
                store.savePost(
                    USER, target.id, existing?.id, revision, kind, title.trim(), body.trim(), parent,
                    recipients.toSet(), file?.let { ProjectReference(it, version) },
                )
                back()
            }
        }, enabled = title.isNotBlank() && body.isNotBlank() && !conflict && existing?.active != false, modifier = Modifier.testTag("project_post_save")) {
            Text(stringResource(if (existing == null) R.string.wp_publish else R.string.wp_save))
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
    var global by rememberSaveable { mutableStateOf(state.defaultAuto) }
    var policy by rememberSaveable { mutableStateOf(task.policy) }
    var pause by rememberSaveable { mutableStateOf(task.pauseAuto) }
    var limit by rememberSaveable { mutableStateOf(task.wakeLimit.toString()) }
    var budget by rememberSaveable { mutableStateOf(task.budget?.toString().orEmpty()) }
    val members = remember { state.team(task.id).toMutableStateList() }
    val others = state.tasks.filter { it.projectId == task.projectId && it.id != task.id }
    val policies = WakePolicy.entries.map { it to it.label() }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    ProjectForm {
        ProjectHeader(stringResource(R.string.wp_rules))
        Text(task.name, style = MaterialTheme.typography.titleSmall)
        ProjectToggle(stringResource(R.string.wp_global_auto), global) { global = it }
        ProjectPicker(R.string.wp_task_policy, policies.filter { it.first != WakePolicy.ALLOW_LIST }, policy) { policy = it }
        ProjectToggle(stringResource(R.string.wp_pause_auto), pause) { pause = it }
        ProjectField(R.string.wp_limit, limit, number = true) { limit = it }
        ProjectField(R.string.wp_budget, budget, number = true) { budget = it }
        Text(stringResource(R.string.wp_rules_help), style = MaterialTheme.typography.bodySmall)
        members.forEachIndexed { index, member ->
            ProjectHeader(member.signature) {
                SmallAction(if (editing == member.id) R.string.wp_collapse else R.string.settings) {
                    editing = member.id.takeIf { it != editing }
                }
            }
            if (editing == member.id) {
                ProjectToggle(stringResource(R.string.wp_maintain), member.maintain) { members[index] = member.copy(maintain = it) }
                ProjectPicker(R.string.wp_member_policy, policies.filter { it.first != WakePolicy.AUTO }, member.policy) {
                    members[index] = member.copy(policy = it)
                }
                if (member.policy == WakePolicy.ALLOW_LIST) {
                    val sources = listOf(USER to stringResource(R.string.wp_user)) + members.filter { it.id != member.id }.map { it.id to it.signature }
                    sources.forEach { (id, name) ->
                        ProjectToggle(name, id in member.allowedSources) {
                            members[index] = member.copy(allowedSources = if (it) member.allowedSources + id else member.allowedSources - id)
                        }
                    }
                }
                others.forEach { dest ->
                    ProjectToggle(stringResource(R.string.wp_send_to, dest.name), dest.id in member.sendTo) {
                        members[index] = member.copy(sendTo = if (it) member.sendTo + dest.id else member.sendTo - dest.id)
                    }
                }
            }
        }
        Button(onClick = {
            val updated = task.copy(policy = policy, pauseAuto = pause, budget = budget.toIntOrNull(), wakeLimit = limit.toInt())
            perform { store.saveRules(updated, members.toList(), global); back() }
        }, enabled = (limit.toIntOrNull() ?: 0) > 0 && (budget.isBlank() || (budget.toIntOrNull() ?: 0) > 0)) {
            Text(stringResource(R.string.wp_save))
        }
    }
}
