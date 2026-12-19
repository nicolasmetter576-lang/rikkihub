package me.rerere.rikkihub.ui.components.message

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.creator.CreatorAction
import me.rerere.rikkihub.data.creator.CreatorChange
import me.rerere.rikkihub.data.creator.CreatorResult
import me.rerere.rikkihub.data.creator.CreatorSkillService
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.Glyphs
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

@Composable
internal fun configurationResults(conversationId: Uuid): Map<String, CreatorResult> = key(conversationId) {
    val service = koinInject<CreatorSkillService>()
    val results by remember(service) {
        service.revision.map { service.results(conversationId).associateBy(CreatorResult::messageId) }
    }.collectAsStateWithLifecycle(emptyMap())
    results
}

@Composable
internal fun MessageConfiguration(
    node: MessageNode,
    results: Map<String, CreatorResult>,
    onUpdate: (MessageNode) -> Unit,
) {
    val result = results[node.currentMessage.id.toString()]
    if (result == null) {
        val index = node.messages.indexOfLast { it.id.toString() in results }
        if (index >= 0) {
            TextButton(onClick = { onUpdate(node.copy(selectIndex = index)) }) {
                Text(stringResource(R.string.configuration_original, index + 1))
            }
        }
        return
    }
    val service = koinInject<CreatorSkillService>()
    val scope = koinInject<AppScope>()
    var busy by remember(result) { mutableStateOf(false) }
    var error by remember(result) { mutableStateOf<String?>(null) }
    val failure = stringResource(R.string.configuration_action_failed)
    fun act(action: String, itemId: String? = null) {
        busy = true
        error = null
        scope.launch {
            try {
                service.act(CreatorAction(result.conversationId, result.messageId, result.revision, action, itemId))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message?.takeIf { it.isNotBlank() } ?: failure
            } finally {
                busy = false
            }
        }
    }

    val (applied, others) = result.items.partition { it.status == "applied" || it.status == "kept" }
    if (applied.isNotEmpty()) {
        key(result.messageId, "applied") {
            ChangeSummary(applied) {
                TextButton(
                    onClick = { act("undo") },
                    enabled = !busy,
                    modifier = Modifier.widthIn(max = 128.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp),
                ) {
                    Text(if (applied.size == 1) stringResource(R.string.configuration_undo)
                        else stringResource(R.string.configuration_undo_count, applied.size))
                }
            }
            applied.filter { it.reason.isNotBlank() }.forEach { change ->
                SelectionContainer {
                    Text(
                        stringResource(R.string.configuration_undo_failed, change.title, change.reason),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
    others.forEach { change ->
        key(result.messageId, change.id) {
            if (change.status == "permission") {
                SelectionContainer {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(change.title, style = MaterialTheme.typography.titleSmall)
                        Text(change.reason, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                ConfigurationPermissionActions(change.permissionTool, enabled = !busy) { allow ->
                    act(if (allow) "allow" else "deny", change.id)
                }
            } else {
                ChangeSummary(listOf(change)) {
                    val waiting = change.status == "running" && change.waiting
                    if (waiting || change.status == "failed") {
                        TextButton(
                            onClick = { act(if (waiting) "cancel" else "retry", change.id) },
                            enabled = !busy,
                            modifier = Modifier.widthIn(max = 128.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp),
                        ) { Text(stringResource(if (waiting) R.string.stop else R.string.configuration_retry)) }
                    }
                }
            }
            if (change.status == "confirm_delete") {
                SelectionContainer {
                    Text(change.reason.ifBlank { stringResource(R.string.configuration_delete_warning, change.title) },
                        style = MaterialTheme.typography.bodyMedium)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { act("keep", change.id) }, enabled = !busy, modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.configuration_keep))
                    }
                    TextButton(onClick = { act("delete", change.id) }, enabled = !busy, modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
    if (busy) Text(stringResource(R.string.configuration_working), style = MaterialTheme.typography.bodySmall)
    error?.let { SelectionContainer { Text(it, color = MaterialTheme.colorScheme.error) } }
}

@Composable
internal fun ConfigurationPermissionActions(
    toolName: String,
    count: String? = null,
    enabled: Boolean = true,
    respond: (Boolean) -> Unit,
) {
    val read = toolName == BuiltinToolIds.CREATOR_READ_OBJECT
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        TextButton(onClick = { respond(false) }, enabled = enabled, modifier = Modifier.weight(1f)) {
            Text(stringResource(if (read) R.string.configuration_skip_read else R.string.configuration_skip_test))
        }
        TextButton(onClick = { respond(true) }, enabled = enabled, modifier = Modifier.weight(1f)) {
            Text(when {
                !read -> stringResource(R.string.configuration_test_once)
                count != null -> stringResource(R.string.configuration_read_once, count)
                else -> stringResource(R.string.configuration_read_allow)
            })
        }
    }
}

@Composable
private fun ChangeSummary(changes: List<CreatorChange>, action: @Composable () -> Unit) {
    val single = changes.singleOrNull()
    val failed = single?.status == "failed"
    val reason = single?.takeIf { it.status !in setOf("confirm_delete", "applied", "kept") }?.reason.orEmpty()
    val hasDetails = single == null || single.diff.isNotEmpty() || reason.isNotBlank()
    var expanded by rememberSaveable { mutableStateOf(false) }
    val summary = if (single != null) changeLabel(single) else {
        val kept = changes.count { it.status == "kept" }
        listOfNotNull(
            if (kept < changes.size) stringResource(R.string.configuration_applied_count, changes.size - kept) else null,
            if (kept > 0) stringResource(R.string.configuration_kept_count, kept) else null,
        ).joinToString(" · ")
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).heightIn(min = 40.dp)
                .then(if (hasDetails) Modifier.clickable { expanded = !expanded } else Modifier)
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            val short = if (reason.isBlank() || expanded) summary else "$summary · $reason"
            Text(
                short, modifier = Modifier.weight(1f, fill = false),
                style = MaterialTheme.typography.bodyMedium,
                color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                maxLines = if (expanded || !hasDetails) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis,
            )
            if (hasDetails) GlyphIcon(if (expanded) Glyphs.Collapse else Glyphs.Expand, null, size = 14.dp)
        }
        action()
    }
    if (hasDetails && expanded) SelectionContainer {
        Column(Modifier.fillMaxWidth().padding(bottom = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            changes.forEach { change ->
                if (single == null) Text(changeLabel(change), style = MaterialTheme.typography.labelLarge)
                if (reason.isNotBlank()) Text(reason, style = MaterialTheme.typography.bodyMedium)
                change.diff.forEach { line ->
                    Text(line.path, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        if (line.secret) stringResource(R.string.configuration_hidden)
                        else line.after ?: stringResource(R.string.configuration_removed),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
}

@Composable
private fun changeLabel(change: CreatorChange): String {
    if (change.status == "confirm_delete" || change.status == "running" && change.reason.isNotBlank()) return change.title
    val label = when (change.status) {
        "running" -> R.string.configuration_saving
        "applied" -> R.string.configuration_applied
        "failed" -> R.string.configuration_failed
        "undone" -> R.string.configuration_undone
        "kept" -> R.string.configuration_kept
        else -> R.string.configuration_checking
    }
    return stringResource(label, change.title)
}
