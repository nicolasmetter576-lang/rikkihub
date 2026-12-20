package me.rerere.rikkihub.ui.components.ai

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.model.SubagentEdit
import me.rerere.rikkihub.data.model.SubagentState
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.ui.components.ui.Checkbox
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

@Composable
internal fun WorkerSourceAccess(assistantId: Uuid, matches: (String) -> Boolean) {
    var open by remember(assistantId) { mutableStateOf(false) }
    TextButton(onClick = { open = true }) { Text(stringResource(R.string.external_access)) }
    if (!open) return
    val chat: ChatService = koinInject()
    val scope = rememberCoroutineScope()
    var state by remember(assistantId) { mutableStateOf<SubagentState?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    suspend fun load(edit: SubagentEdit? = null) {
        if (busy) return
        busy = true
        failed = false
        try {
            state = withContext(Dispatchers.IO) {
                if (edit == null) chat.subagentState(assistantId, null) else chat.editSubagents(assistantId, null, edit)
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            failed = true
        } finally {
            busy = false
        }
    }
    LaunchedEffect(assistantId) { load() }
    ModalBottomSheet(onDismissRequest = { if (!busy) open = false }) {
        val snapshot = state
        val sources = snapshot?.sources.orEmpty().filter { matches(it.id) }
        LazyColumn(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            item {
                Text(stringResource(R.string.external_access), style = MaterialTheme.typography.titleLarge)
                Text(stringResource(R.string.specialist_external_warning), style = MaterialTheme.typography.bodySmall)
                if (matches("search_web")) Text(stringResource(R.string.external_search_scope), style = MaterialTheme.typography.bodySmall)
            }
            if (failed) item {
                Text(stringResource(R.string.collab_save_failed), color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { scope.launch { load() } }) { Text(stringResource(R.string.dispatch_repair)) }
            }
            if (sources.isEmpty() && !failed) item {
                Text(stringResource(if (busy) R.string.collab_checking else R.string.external_unavailable))
            }
            for (source in sources) {
                item(source.id) {
                    Text(source.name, style = MaterialTheme.typography.titleMedium)
                    if (!source.available) Text(stringResource(R.string.external_unavailable))
                    if (source.id == "memory_write") Text(stringResource(R.string.specialist_memory_warning))
                }
                items(source.tools) { Text(it, style = MaterialTheme.typography.bodySmall) }
                items(source.recipients, key = { "${source.id}/${it.id}" }) { person ->
                    fun save(value: Boolean?) {
                        scope.launch {
                            load(SubagentEdit(checkNotNull(snapshot).revision, "source", value,
                                source = source.id, recipient = person.id))
                        }
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Row(
                            Modifier.weight(1f).toggleable(person.selected, !busy && !failed, Role.Checkbox) { save(it) },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(person.selected, onCheckedChange = null, modifier = Modifier.padding(12.dp))
                            Text("${person.name} · ${person.key}")
                        }
                        if (person.override != null) TextButton(onClick = { save(null) }, enabled = !busy && !failed) {
                            Text(stringResource(R.string.external_restore))
                        }
                    }
                }
            }
        }
    }
}
