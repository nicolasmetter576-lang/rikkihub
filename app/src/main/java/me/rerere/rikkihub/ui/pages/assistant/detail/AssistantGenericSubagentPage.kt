package me.rerere.rikkihub.ui.pages.assistant.detail

import me.rerere.rikkihub.ui.theme.LocalFinishes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.context.ConfirmDetailExit
import me.rerere.rikkihub.data.model.GenericSubagentDefaults
import me.rerere.rikkihub.data.model.SubagentEdit
import me.rerere.rikkihub.data.model.SubagentState
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.switchItem
import me.rerere.rikkihub.ui.pages.chat.Hint
import me.rerere.rikkihub.ui.pages.chat.SubagentModelRow
import me.rerere.rikkihub.ui.theme.AppSpacing
import org.koin.compose.koinInject

@Composable
fun AssistantGenericSubagentPage(id: String) {
    val owner = remember(id) { Uuid.parse(id) }
    val chat: ChatService = koinInject()
    val scope = rememberCoroutineScope()
    var state by remember(id) { mutableStateOf<SubagentState?>(null) }
    var busy by remember(id) { mutableStateOf(false) }
    var failed by remember(id) { mutableStateOf(false) }

    suspend fun load(edit: SubagentEdit? = null) {
        if (busy) return
        busy = true
        failed = false
        try {
            state = withContext(Dispatchers.IO) {
                if (edit == null) chat.subagentState(owner, null) else chat.editSubagents(owner, null, edit)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        } finally {
            busy = false
        }
    }
    LaunchedEffect(owner) { load() }
    if (state != null && busy) ConfirmDetailExit(dirty = { false }, discard = {}, busy = { busy })

    Scaffold(
        topBar = {
            AppTopBar(
                title = { Text(stringResource(R.string.dispatch_generic)) },
                navigationIcon = { BackButton() },
            )
        },
        containerColor = LocalFinishes.current.linen,
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(AppSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(AppSpacing.sm),
        ) {
            if (failed) {
                Hint(stringResource(R.string.collab_save_failed), warning = true)
                TextButton(onClick = { scope.launch { load() } }) { Text(stringResource(R.string.dispatch_repair)) }
            }
            val current = state
            if (current == null) {
                if (busy) Hint(stringResource(R.string.collab_checking))
                return@Column
            }
            val defaults = current.defaults
            val editable = !busy && !failed
            fun update(next: GenericSubagentDefaults) {
                scope.launch { load(SubagentEdit(current.revision, "defaults", defaults = next)) }
            }
            CardGroup {
                switchItem(
                    checked = current.generic,
                    enabled = editable,
                    onCheckedChange = { scope.launch { load(SubagentEdit(current.revision, "generic", it)) } },
                ) { Text(stringResource(R.string.assistant_page_enabled)) }
                formItem {
                    SubagentModelRow(stringResource(R.string.workspace_detail_subagent_model), defaults.modelId, editable, false, defaults.cliEffort) { id, effort ->
                        update(defaults.copy(modelId = id, cliEffort = effort))
                    }
                }
                switchItem(defaults.allowContext, { update(defaults.copy(allowContext = it)) }, enabled = editable) {
                    Text(stringResource(R.string.dispatch_context))
                }
                switchItem(defaults.requireApproval, { update(defaults.copy(requireApproval = it)) }, enabled = editable) {
                    Text(stringResource(R.string.dispatch_ask))
                }
            }
            CardGroup(title = { Text(stringResource(R.string.specialist_permissions)) }) {
                switchItem(defaults.webSearch, { update(defaults.copy(webSearch = it)) }, enabled = editable) {
                    Text(stringResource(R.string.generic_web_search))
                }
                switchItem(defaults.webRead, { update(defaults.copy(webRead = it)) }, enabled = editable) {
                    Text(stringResource(R.string.generic_web_read))
                }
                switchItem(defaults.externalRead, { update(defaults.copy(externalRead = it)) }, enabled = editable) {
                    Text(stringResource(R.string.generic_external_read))
                }
                switchItem(defaults.memoryRead, { update(defaults.copy(memoryRead = it)) }, enabled = editable) {
                    Text(stringResource(R.string.specialist_memory_read))
                }
                switchItem(
                    checked = defaults.memoryWrite,
                    onCheckedChange = { update(defaults.copy(memoryWrite = it)) },
                    enabled = editable,
                    supportingContent = { Text(stringResource(R.string.specialist_memory_warning)) },
                ) { Text(stringResource(R.string.specialist_memory_write)) }
            }
            Hint(stringResource(R.string.generic_inherit))
            if (current.legacyWorkspace) Hint(stringResource(R.string.dispatch_generic_limit))
        }
    }
}
