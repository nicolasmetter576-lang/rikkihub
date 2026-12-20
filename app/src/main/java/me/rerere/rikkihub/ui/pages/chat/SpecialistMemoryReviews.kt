package me.rerere.rikkihub.ui.pages.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import me.rerere.rikkihub.ui.components.ui.Checkbox
import me.rerere.rikkihub.ui.components.ui.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.tools.MemoryToolNames
import me.rerere.rikkihub.data.ai.tools.SpecialistApprovals
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalToaster
import org.koin.compose.koinInject

@Composable
internal fun SpecialistMemoryReviews(conversationId: String, taskId: String? = null) {
    val approvals = koinInject<SpecialistApprovals>()
    val pending by approvals.pending.collectAsStateWithLifecycle()
    val requests = remember(conversationId, pending, taskId) {
        pending.filter { it.conversationId == conversationId && (taskId == null || taskId == it.taskId) }
    }
    if (requests.isEmpty()) return
    val first = requests.firstOrNull() ?: return
    var selected by remember(conversationId) { mutableStateOf<String?>(null) }
    val review = requests.singleOrNull { it.id == selected }
    val item = review ?: first
    val dispatch = item.operation == "dispatch"
    val external = item.operation.startsWith("mcp:")
    val workspace = item.operation.startsWith("workspace:")
    val title = if (external) "MCP · ${item.name}" else if (workspace) {
        val action = when (val id = item.operation.substringAfter(':')) {
            "workspace_read_file", "workspace_search", "workspace_list_files" -> stringResource(R.string.workspace_detail_tool_read_file)
            "workspace_write_file" -> stringResource(R.string.workspace_detail_tool_write_file)
            "workspace_edit_file" -> stringResource(R.string.workspace_detail_tool_edit_file)
            "workspace_shell", "bash" -> stringResource(R.string.workspace_detail_tool_shell)
            else -> id
        }
        "$action · ${item.name}"
    } else if (dispatch) stringResource(R.string.dispatch_confirm_model, item.name) else {
        val operation = stringResource(when (item.operation) {
            MemoryToolNames.DELETE -> R.string.specialist_memory_delete
            MemoryToolNames.APPEND -> R.string.specialist_memory_append
            MemoryToolNames.STR_REPLACE -> R.string.specialist_memory_replace
            else -> if (item.before == null) R.string.specialist_memory_create else R.string.specialist_memory_overwrite
        })
        val target = stringResource(if (item.global) R.string.specialist_memory_global else R.string.specialist_memory_current)
        "$operation · $target"
    }
    val destructive = !dispatch && (item.operation == MemoryToolNames.DELETE || item.before != null && item.after.isNullOrBlank())
    Surface(
        Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
        shape = MaterialTheme.shapes.medium,
        color = if (destructive) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.tertiaryContainer,
    ) {
        Row(
            Modifier.clickable { selected = item.id }.padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.labelLarge)
                if (!dispatch && (!workspace || item.path.isNotEmpty())) Text(if (workspace || external) item.path else "${item.name} · ${item.path}", maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall)
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(stringResource(R.string.specialist_memory_review, requests.size), style = MaterialTheme.typography.labelLarge)
            }
        }
    }
    if (review == null) return
    val toaster = LocalToaster.current
    val expired = stringResource(R.string.specialist_memory_expired)
    fun decide(allow: Boolean) {
        if (!approvals.resolve(conversationId, item.id, allow)) toaster.show(expired, type = ToastType.Error)
        selected = null
    }
    ModalBottomSheet(
        onDismissRequest = { selected = null },
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        Column(
            Modifier.fillMaxWidth().heightIn(max = 600.dp).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (requests.size > 1) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    requests.forEachIndexed { index, request ->
                        FilterChip(
                            selected = request.id == item.id,
                            onClick = { selected = request.id },
                            label = { Text("${index + 1} · ${request.name}") },
                        )
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            }
            key(item.id) {
                var confirmed by remember { mutableStateOf(false) }
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (workspace || external) {
                        ReviewText(item.path.ifBlank { title }, item.after.orEmpty(), false)
                    } else if (dispatch) {
                        ReviewText(stringResource(R.string.dispatch_task), item.after.orEmpty(), false)
                    } else {
                        Text(item.name, style = MaterialTheme.typography.titleSmall)
                        Text(item.path, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                        if (item.global) Text(stringResource(R.string.specialist_memory_shared), color = MaterialTheme.colorScheme.error)
                        item.before?.let { ReviewText(stringResource(R.string.specialist_memory_before), it, true) }
                        item.after?.let { ReviewText(stringResource(R.string.specialist_memory_after), it, false) }
                    }
                    if (destructive) {
                        Row(
                            Modifier.fillMaxWidth().toggleable(confirmed, role = Role.Checkbox, onValueChange = { confirmed = it }),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(confirmed, onCheckedChange = null, modifier = Modifier.padding(12.dp))
                            Text(stringResource(R.string.specialist_memory_confirm), color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = { decide(false) }) { Text(stringResource(R.string.specialist_memory_deny)) }
                    FilledTonalButton(
                        onClick = { decide(true) },
                        enabled = if (dispatch || workspace || external) !item.after.isNullOrBlank()
                            else item.operation in MemoryToolNames.WRITES && (!destructive || confirmed && item.before != null),
                        colors = if (destructive) ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        ) else null,
                    ) {
                        Text(stringResource(if (destructive) R.string.confirm_delete else R.string.specialist_memory_allow))
                    }
                }
            }
        }
    }
}

@Composable
private fun ReviewText(label: String, body: String, before: Boolean) {
    Text(label, style = MaterialTheme.typography.labelLarge)
    Surface(
        shape = MaterialTheme.shapes.small,
        color = if (before) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        SelectionContainer {
            Text(body.ifEmpty { stringResource(R.string.specialist_memory_empty) }, Modifier.padding(10.dp),
                fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
        }
    }
}
