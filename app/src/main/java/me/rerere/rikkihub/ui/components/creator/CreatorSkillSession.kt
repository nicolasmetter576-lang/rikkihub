package me.rerere.rikkihub.ui.components.creator

import me.rerere.rikkihub.data.datastore.acceptsSavedSelection
import me.rerere.rikkihub.ui.components.ai.selectionLabel
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.ai.tools.isToolCapableChatModel
import me.rerere.rikkihub.data.creator.CreatorSkillAction
import me.rerere.rikkihub.data.creator.CreatorSkillRecord
import me.rerere.rikkihub.data.creator.definition.CreatorAssistantDefinition
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.data.management.proposal.ProposalStatus
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.ui.components.ai.ModelListSheet
import me.rerere.rikkihub.ui.components.ai.rememberModelListState
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Checkbox
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalSettings
import kotlin.uuid.Uuid

@Composable
internal fun ColumnScope.SkillSession(
    launcher: CreatorSkillLauncher,
    input: CreatorSkillAction,
    record: CreatorSkillRecord?,
    enabled: Boolean,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val nav = LocalNavController.current
    val settings = LocalSettings.current
    val providers = settings.providers
    fun ProviderSetting.available() = acceptsSavedSelection && this !is ProviderSetting.Siwc
    val picker = rememberModelListState(Uuid.parseOrNull(input.modelId), providers, ModelType.CHAT) { model, provider ->
        provider.available() && isToolCapableChatModel(model) && model.findProvider(providers)?.available() == true
    }
    val model = picker.currentModel
    val provider = model?.findProvider(providers)
    val route = if (model != null && provider != null && provider.available() && isToolCapableChatModel(model) &&
        model.findProvider(providers, checkOverwrite = false)?.available() == true
    ) "${provider.name} · ${model.selectionLabel(providers, input.cliEffort)}" else null
    val destination = route ?: model?.takeIf { provider is ProviderSetting.AntigravityCli }
        ?.selectionLabel(providers, input.cliEffort) ?: stringResource(R.string.model_list_select_model)
    val editable = launcher.editing || record == null || record.status in setOf("draft", "error", "stopped")
    val conflicted = launcher.conflicted(record)
    val busy = launcher.busy
    val error = launcher.error.ifBlank { record?.error.orEmpty() }
    if (conflicted) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.creator_skill_changed), Modifier.weight(1f),
                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
            )
            SkillLink(R.string.creator_skill_keep_copy, onClick = launcher::keepCopy)
        }
    } else if (error.isNotBlank()) {
        var expanded by remember(error) { mutableStateOf(false) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                error,
                Modifier.weight(1f).clickable { expanded = !expanded },
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                maxLines = if (expanded) 5 else 2, overflow = TextOverflow.Ellipsis,
            )
            if (!editable) SkillLink(R.string.file_manager_refresh, !busy) { launcher.dispatch("refresh") }
        }
    }
    if (editable) {
        val focus = remember { FocusRequester() }
        val target = settings.assistants.firstOrNull { it.id.toString() == input.targetId }
        var choosingTarget by remember { mutableStateOf(false) }
        var editingQuote by remember { mutableStateOf(false) }
        if (choosingTarget) {
            SkillLink(R.string.back) { choosingTarget = false }
            LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false)) {
                items(settings.assistants.filterNot { CreatorAssistantDefinition.isCreator(it.id) }, key = { it.id }) { item ->
                    Text(
                        assistantLabel(item), Modifier.fillMaxWidth().clickable {
                            launcher.update(input.copy(targetId = item.id.toString()))
                            choosingTarget = false
                        }.padding(vertical = 10.dp),
                        color = if (target?.id == item.id) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
            return
        }
        if (editingQuote) {
            OutlinedTextField(
                value = input.quote, onValueChange = { launcher.update(input.copy(quote = it)) },
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false).testTag("creator_skill_quote"),
                minLines = 3, maxLines = 12,
                label = { Text(stringResource(R.string.creator_skill_quote, input.quote.codePointCount(0, input.quote.length))) },
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                SkillLink(R.string.chat_page_conversation_system_prompt_clear) {
                    launcher.update(input.copy(quote = ""))
                    editingQuote = false
                }
                SkillLink(R.string.confirm) { editingQuote = false }
            }
            return
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(
                onClick = { keyboard?.hide(); choosingTarget = true }, enabled = !busy,
                contentPadding = PaddingValues(horizontal = 4.dp), modifier = Modifier.weight(1f),
            ) {
                val name = target?.let { assistantLabel(it) } ?: stringResource(R.string.creator_skill_select_target)
                Text(stringResource(R.string.creator_skill_target, name), maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            TextButton(
                onClick = { keyboard?.hide(); picker.open() }, enabled = !busy,
                contentPadding = PaddingValues(horizontal = 4.dp), modifier = Modifier.weight(1.2f),
            ) {
                Text(destination, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        ModelListSheet(picker, currentCliEffort = input.cliEffort, onSelectWithEffort = { selected, effort ->
            launcher.update(input.copy(modelId = selected.id.toString(), cliEffort = effort))
        })
        if (input.quote.isNotEmpty()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.creator_skill_quote, input.quote.codePointCount(0, input.quote.length)) +
                        " · " + input.quote.take(80),
                    Modifier.weight(1f).clickable(enabled = !busy) { editingQuote = true }.padding(vertical = 8.dp),
                    maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall,
                )
                SkillLink(R.string.edit, !busy) { editingQuote = true }
                SkillLink(R.string.chat_page_conversation_system_prompt_clear, !busy) {
                    launcher.update(input.copy(quote = ""))
                }
            }
        }
        val showRestore = record?.canRestore == true
        val hint = stringResource(R.string.creator_skill_example)
        Row(
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = input.prompt,
                onValueChange = { launcher.update(input.copy(prompt = it)) },
                modifier = Modifier.weight(1f).focusRequester(focus).testTag("creator_skill_input"),
                enabled = !busy, minLines = 2, maxLines = 5,
                placeholder = { Text(hint, style = MaterialTheme.typography.bodyMedium) },
            )
            Button(
                onClick = {
                    when {
                        route == null -> picker.open()
                        input.prompt.isBlank() -> focus.requestFocus()
                        else -> {
                            keyboard?.hide()
                            launcher.dispatch("send")
                        }
                    }
                },
                enabled = !busy && enabled && !conflicted,
                modifier = Modifier.testTag("creator_skill_send"),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            ) { Text(stringResource(R.string.send)) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            SkillLink(R.string.creator_skill_hide_keyboard) { keyboard?.hide() }
            if (showRestore && !conflicted) {
                SkillLink(R.string.creator_skill_restore, !busy) { launcher.dispatch("restore") }
            } else if (input.prompt.isBlank()) {
                SkillLink(R.string.creator_skill_example_action, !busy) { launcher.update(input.copy(prompt = hint)) }
            }
            SkillLink(R.string.setting_provider_page_title) { launcher.flush(); nav.navigate(Screen.SettingProvider) }
        }
        LaunchedEffect(input.id, enabled) {
            if (enabled && !busy && (record == null || record.status == "draft")) focus.requestFocus()
        }
    } else {
        when (record.status) {
            "running", "permission" -> {
                val requesting = record.status == "permission"
                Column(
                    Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(destination, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    SelectionContainer {
                        Text(if (requesting) record.permission else record.progress.ifBlank { stringResource(R.string.creator_skill_running) })
                    }
                }
                Row(
                    Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (requesting) {
                        OutlinedButton(
                            modifier = Modifier.weight(1f), enabled = !busy,
                            onClick = { launcher.dispatch("deny", record) },
                        ) { Text(stringResource(R.string.creator_review_reject)) }
                        Button(
                            modifier = Modifier.weight(1f).testTag("creator_skill_allow"), enabled = !busy && enabled,
                            onClick = { launcher.dispatch("allow", record) },
                        ) { Text(stringResource(R.string.creator_skill_allow)) }
                    } else {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.weight(1f))
                    }
                    SkillLink(R.string.stop, !busy) { launcher.dispatch("stop", record) }
                }
            }
            else -> SkillReview(launcher, record)
        }
    }
}

@Composable
private fun assistantLabel(assistant: Assistant): String {
    val settings = LocalSettings.current
    val name = assistant.name.ifBlank { stringResource(R.string.assistant_page_default_assistant) }
    val duplicate = settings.assistants.any { it.id != assistant.id && it.name == assistant.name }
    val tag = settings.assistantTags.firstOrNull { it.id in assistant.tags }?.name
    return listOfNotNull(
        name, tag, assistant.cardNote.takeIf { duplicate && it.isNotBlank() },
        if (duplicate) "#${assistant.id.toString().take(6)}" else null,
    ).joinToString(" · ")
}

@Composable
private fun ColumnScope.SkillReview(launcher: CreatorSkillLauncher, record: CreatorSkillRecord) {
    val proposals = record.proposals
    val pending = proposals.filter { it.status == "pending_approval" }
    var selected by remember(record.id, record.revision) {
        mutableStateOf(pending.singleOrNull()?.let { setOf(it.id) }.orEmpty())
    }
    val selection = pending.filter { it.id in selected }
    val frozen = selection.associate { it.id to it.digest }
    val busy = launcher.busy || record.status == "recovery"
    val undoIds = proposals.filter { it.status in setOf("pending_approval", "applied") }.mapNotNull { it.undoOf }
    val expires = pending.minOfOrNull { it.expiresAt }
    LaunchedEffect(record.id, record.revision, expires) {
        if (expires != null) {
            delay((expires - System.currentTimeMillis()).coerceAtLeast(1))
            launcher.dispatch("refresh")
        }
    }
    LazyColumn(
        Modifier.fillMaxWidth().weight(1f, fill = false).testTag("creator_skill_review"),
        verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(vertical = 4.dp),
    ) {
        if (record.reply.isNotBlank()) {
            item {
                ReviewValue(record.reply, initiallyOpen = pending.isEmpty())
            }
        }
        if (pending.size > 1) {
            item {
                Text(
                    stringResource(R.string.creator_skill_batch), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (record.canRestore) {
            item {
                SkillLink(R.string.creator_skill_restore, !busy) { launcher.dispatch("restore", record) }
            }
        }
        proposals.forEachIndexed { index, proposal ->
            val isPending = proposal.status == "pending_approval"
            val status = ProposalStatus.valueOf(proposal.status.uppercase())
            item(key = proposal.id) {
                if (index > 0) HorizontalDivider(Modifier.padding(bottom = 8.dp))
                val choose = {
                    selected = if (proposal.id in selected) selected - proposal.id else selected + proposal.id
                }
                Row(
                    Modifier.fillMaxWidth().then(
                        if (isPending && pending.size > 1) Modifier.clickable(enabled = !busy, onClick = choose)
                        else Modifier
                    ),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (isPending && pending.size > 1) {
                        Checkbox(checked = proposal.id in selected, enabled = !busy, onCheckedChange = { choose() })
                    }
                    Text(
                        proposal.title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        if (isPending) stringResource(R.string.creator_skill_review) else statusLabel(status),
                        style = MaterialTheme.typography.labelMedium, color = statusColor(status),
                    )
                }
                if (proposal.undoOf != null) {
                    Text(stringResource(R.string.creator_skill_undo_preview), style = MaterialTheme.typography.labelLarge)
                }
                if (isPending) {
                    val risk = stringResource(when (proposal.risk) {
                        "high" -> R.string.creator_risk_high
                        "medium" -> R.string.creator_risk_medium
                        else -> R.string.creator_risk_low
                    })
                    Text(
                        listOf(
                            stringResource(R.string.creator_review_risk, risk),
                            stringResource(R.string.creator_skill_expires, skillTime(proposal.expiresAt)),
                        ).joinToString(" · "),
                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (proposal.reason.isNotBlank()) {
                    SelectionContainer {
                        Text(proposal.reason, color = MaterialTheme.colorScheme.error)
                    }
                }
            }
            items(proposal.diff.size) { lineIndex ->
                val line = proposal.diff[lineIndex]
                SelectionContainer {
                    Text(line.path, style = MaterialTheme.typography.labelLarge)
                }
                if (line.secret) {
                    Text(stringResource(R.string.creator_review_secret))
                } else {
                    line.before?.let {
                        ReviewValue(stringResource(R.string.creator_review_before) + "  " + it)
                    }
                    line.after?.let {
                        ReviewValue(stringResource(R.string.creator_review_after) + "  " + it, changed = true)
                    }
                }
            }
            if (isPending || (status == ProposalStatus.APPLIED && proposal.undoOf == null && proposal.id !in undoIds)) {
                item {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        val single = mapOf(proposal.id to proposal.digest)
                        if (isPending) {
                            SkillLink(R.string.creator_cancel_proposal, !busy) { launcher.dispatch("cancel", record, single) }
                        } else if (pending.isEmpty()) {
                            SkillLink(R.string.creator_skill_undo, !busy) { launcher.dispatch("undo", record, single) }
                        }
                    }
                }
            }
        }
        if (proposals.isEmpty() && record.reply.isBlank()) {
            item { Text(stringResource(R.string.creator_skill_no_changes)) }
        }
    }
    Row(
        Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val stale = proposals.any { it.status in setOf("expired", "conflict", "failed") }
        SkillLink(if (stale && pending.isEmpty()) R.string.creator_skill_compare else R.string.creator_skill_revise, !busy) {
            launcher.revise(record)
        }
        if (pending.isEmpty()) {
            Spacer(Modifier.weight(1f))
            if (record.status == "recovery") {
                SkillLink(R.string.file_manager_refresh, !launcher.busy) { launcher.dispatch("refresh") }
            } else {
                SkillLink(R.string.creator_skill_new, !busy) { launcher.open(fresh = true) }
            }
        } else {
            OutlinedButton(
                onClick = { launcher.dispatch("reject", record, frozen) }, enabled = !busy && selection.isNotEmpty(),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
            ) { Text(stringResource(R.string.creator_review_reject)) }
            val canApply = selection.isNotEmpty() && selection.all { it.canApply }
            val single = selection.singleOrNull()
            Button(
                onClick = {
                    if (canApply) launcher.dispatch("approve", record, frozen)
                    else launcher.dispatch("refresh")
                },
                enabled = !busy && selection.isNotEmpty(), modifier = Modifier.weight(1f).testTag("creator_skill_apply"),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
            ) {
                Text(when {
                    launcher.busy -> stringResource(R.string.creator_status_applying)
                    selection.isEmpty() -> stringResource(R.string.creator_skill_choose)
                    !canApply -> stringResource(R.string.file_manager_refresh)
                    single?.undoOf != null -> stringResource(R.string.history_page_undo)
                    single != null -> stringResource(R.string.creator_skill_apply, single.count)
                    else -> stringResource(R.string.creator_skill_apply_batch, selection.size)
                })
            }
        }
    }
}

@Composable
private fun ReviewValue(value: String, changed: Boolean = false, initiallyOpen: Boolean = false) {
    var expanded by remember(value) { mutableStateOf(initiallyOpen) }
    val long = value.length > 260 || value.count { it == '\n' } > 6
    SelectionContainer {
        Text(
            text = if (long && !expanded) value.take(260).lineSequence().take(7).joinToString("\n") + "…" else value,
            style = MaterialTheme.typography.bodyMedium,
            color = if (changed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
        )
    }
    if (long) SkillLink(if (expanded) R.string.prompt_layout_collapse else R.string.prompt_layout_expand) {
        expanded = !expanded
    }
}
