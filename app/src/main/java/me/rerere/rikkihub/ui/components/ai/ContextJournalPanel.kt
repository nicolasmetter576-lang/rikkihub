package me.rerere.rikkihub.ui.components.ai

import android.content.Context
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.cli.arr
import me.rerere.rikkihub.data.cli.str
import me.rerere.rikkihub.service.ContextEntry
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.service.ContextPage
import me.rerere.rikkihub.service.ContextPreferences
import me.rerere.rikkihub.service.ContextRecord
import me.rerere.rikkihub.ui.components.richtext.withFindHighlight
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.Switch
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.pages.extensions.workspace.WORKSPACE_FIND_LIMIT
import me.rerere.rikkihub.ui.pages.extensions.workspace.workspaceFindMatches
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.utils.JsonInstantPretty
import me.rerere.rikkihub.utils.generateUnifiedDiff
import me.rerere.rikkihub.utils.writeClipboardText
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.uuid.Uuid

private val journalTime = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())
private val actionPadding = PaddingValues(horizontal = AppSpacing.xs, vertical = AppSpacing.xxs)

private data class SelectedEntry(val entry: ContextEntry, val role: String, val createdAt: Long)

@Composable
internal fun ContextJournalPanel(
    conversationId: Uuid,
    initialAnchor: String?,
    initialRole: String,
    onInspectRole: ((String) -> Unit)?,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val changes by ContextJournal.changes.collectAsState()
    var refresh by remember { mutableIntStateOf(0) }
    var settings by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<Int?>(null) }
    var loading by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var anchor by remember { mutableStateOf(initialAnchor) }
    var offset by remember { mutableIntStateOf(0) }
    var page by remember { mutableStateOf<ContextPage?>(null) }
    var expanded by remember { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<SelectedEntry?>(null) }
    var baseline by remember { mutableStateOf<SelectedEntry?>(null) }
    var deleting by remember { mutableStateOf<String?>(null) }
    val list = rememberLazyListState()

    fun change(action: suspend () -> Unit) {
        busy = true
        errorMessage = null
        scope.launch {
            try {
                action()
                refresh++
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                errorMessage = R.string.journal_storage_error
            } finally {
                busy = false
            }
        }
    }

    LaunchedEffect(query, anchor, offset, changes, refresh, selected, settings) {
        if (selected != null || settings) return@LaunchedEffect
        loading = true
        try {
            if (query.isNotBlank()) delay(250)
            val result = ContextJournal.page(conversationId, query, anchor, offset)
            if (offset > 0 && result.records.isEmpty()) offset -= 20 else page = result
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            errorMessage = R.string.journal_storage_error
        } finally {
            loading = false
        }
    }
    LaunchedEffect(query, anchor, offset) {
        list.scrollToItem(0)
        expanded = null
    }

    val current = page
    if (errorMessage != null || current?.preferences?.failure != null) {
        Text(stringResource(errorMessage ?: R.string.journal_storage_error), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
    if (current == null) {
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }

    deleting?.let { group ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(stringResource(if (group.isEmpty()) R.string.journal_clean else R.string.delete)) },
            text = { Text(stringResource(if (group.isEmpty()) R.string.journal_confirm_clean else R.string.journal_confirm_remove)) },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.cancel)) } },
            confirmButton = {
                TextButton(onClick = {
                    deleting = null
                    change {
                        if (group.isEmpty()) ContextJournal.clearUnlocked(conversationId)
                        else ContextJournal.remove(conversationId, group)
                        baseline = null
                        settings = false
                    }
                }) { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) }
            },
        )
    }

    val entry = selected
    if (entry != null) {
        val back = {
            selected = null
            baseline = null
        }
        BackHandler(onBack = back)
        JournalText(conversationId, entry, baseline, query, back)
        return
    }
    val prefs = current.preferences
    if (settings) {
        BackHandler { settings = false }
        JournalSettings(
            prefs, busy,
            onBack = { settings = false },
            onClean = { deleting = "" },
            onSave = { enabled, optedOut, capacity, archive ->
                change {
                    try {
                        ContextJournal.configure(conversationId, enabled, optedOut, capacity, prefs, archive)
                    } catch (_: IllegalArgumentException) {
                        errorMessage = R.string.settings_write_conflict
                    }
                    settings = false
                }
            },
        )
        return
    }

    val groups = remember(current) { current.records.groupBy { it.group } }
    val target = expanded ?: groups.entries.firstOrNull()?.takeIf { (_, records) ->
        anchor != null || query.isNotBlank() || records.any { row -> row.entries.any { it.kind == "reconstruction" } }
    }?.key
    val first = baseline
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AppSpacing.xxs)) {
        OutlinedTextField(
            value = query,
            onValueChange = {
                query = it
                offset = 0
            },
            placeholder = { Text(stringResource(R.string.journal_search), style = MaterialTheme.typography.bodySmall) },
            textStyle = MaterialTheme.typography.bodySmall,
            singleLine = true,
            modifier = Modifier.weight(1f).testTag("journal_search"),
        )
        TextButton(onClick = { settings = true }, contentPadding = actionPadding, modifier = Modifier.testTag("journal_settings")) {
            Text(stringResource(R.string.settings))
        }
    }
    if (first != null || anchor != null) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    if (first != null) stringResource(R.string.journal_choose_second, first.entry.sequence)
                    else stringResource(R.string.journal_related),
                    style = MaterialTheme.typography.bodySmall,
                )
                if (first != null) EntryCaption(first)
            }
            TextButton(onClick = {
                if (first != null) baseline = null else {
                    anchor = null
                    offset = 0
                }
            }, contentPadding = actionPadding) {
                Text(stringResource(if (first != null) R.string.cancel else R.string.stats_range_all))
            }
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxWidth().fillMaxHeight().testTag("journal_list"),
        state = list,
        verticalArrangement = Arrangement.spacedBy(AppSpacing.xxs),
    ) {
        if (!prefs.enabled || prefs.optedOut) item {
            Text(
                stringResource(if (prefs.optedOut) R.string.journal_excluded else R.string.journal_disabled),
                modifier = Modifier.fillMaxWidth().clickable { settings = true }.padding(vertical = AppSpacing.xs),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        if (groups.isEmpty() && !loading) item {
            Text(
                stringResource(if (query.isNotBlank()) R.string.search_page_no_results else R.string.journal_unrecorded),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(vertical = AppSpacing.sm),
            )
        }
        for ((group, records) in groups) {
            val opened = target == group
            val locked = records.any { it.locked }
            val running = records.any { !it.finished }
            item(key = group) {
                JournalHeader(
                    records, opened, locked, running, busy,
                    onExpand = { expanded = if (opened) "" else group },
                    onLock = { change { ContextJournal.lock(conversationId, group, !locked) } },
                    onRemove = { deleting = group },
                )
            }
            if (!opened) continue
            for (record in records) {
                item(key = "role/${record.id}") {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "${context.roleLabel(record.role)} · ${record.source.uppercase()}",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (record.role == initialRole) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        if (onInspectRole != null && record.role != "compression") {
                            TextButton(onClick = { onInspectRole(record.role) }, contentPadding = actionPadding) {
                                Text(stringResource(R.string.chat_page_context_breakdown_title), style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
                val (reconstructed, remaining) = record.entries.partition { it.kind == "reconstruction" }
                val (archives, observed) = remaining.partition { it.kind == "archive" }
                if (reconstructed.isNotEmpty() || record.source == "agy" && record.finished) item {
                    if (reconstructed.isNotEmpty()) {
                        Text(
                            stringResource(R.string.journal_reconstruction_title) + " · ${reconstructed.size}",
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            stringResource(if (archives.isEmpty()) R.string.journal_reconstruction_notice else R.string.journal_archive_rebuilt),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    } else {
                        Text(
                            stringResource(R.string.journal_reconstruction_absent),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                val observedStart = reconstructed.size + archives.size
                itemsIndexed(reconstructed + archives + observed, key = { _, step -> step.sequence }) { index, step ->
                    val choice = SelectedEntry(step, record.role, record.createdAt)
                    if (archives.isNotEmpty() && index == reconstructed.size) {
                        Text(
                            stringResource(R.string.journal_archive_title) + " · ${archives.size}",
                            style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = AppSpacing.xs),
                        )
                        Text(stringResource(R.string.journal_archive_notice), style = MaterialTheme.typography.bodySmall)
                    }
                    if (record.source == "agy" && index == observedStart) {
                        Text(
                            stringResource(R.string.journal_reconstruction_observed),
                            style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = AppSpacing.xs),
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().clickable {
                            if (first?.entry?.sequence == step.sequence) baseline = null
                            selected = choice
                        }.padding(start = AppSpacing.xs).testTag("journal_step_${step.sequence}"),
                    ) {
                        Column(Modifier.weight(1f).padding(vertical = AppSpacing.xxs)) {
                            Text(
                                if (index < observedStart) step.displayTitle()
                                else "${index - observedStart + 1}. ${step.kindLabel()} · ${step.title}",
                                color = if (step.failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                                style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                "#${step.sequence} · ${Formatter.formatShortFileSize(context, step.bytes)} · ${step.source.ifBlank { step.kind }}",
                                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                        TextButton(
                            onClick = {
                                when (first?.entry?.sequence) {
                                    null -> baseline = choice
                                    step.sequence -> baseline = null
                                    else -> selected = choice
                                }
                            },
                            contentPadding = actionPadding,
                        ) {
                            Text(
                                stringResource(if (first?.entry?.sequence == step.sequence) R.string.cancel else R.string.book_outline_compare),
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                }
            }
        }
        if (offset > 0 || current.more) item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = { offset -= 20 }, enabled = offset > 0 && !loading) {
                    Text(stringResource(R.string.chart_display_previous_page))
                }
                TextButton(onClick = { offset += 20 }, enabled = current.more && !loading) {
                    Text(stringResource(R.string.chart_display_next_page))
                }
            }
        }
    }
}

@Composable
private fun ContextEntry.displayTitle(): String {
    if (kind != "reconstruction") return title
    val step = title.substringBefore(" · ").removePrefix("#").toIntOrNull() ?: return title
    return when (title.substringAfter(" · ")) {
        "PLANNER_RESPONSE" -> stringResource(R.string.journal_reconstruction_model_step, step)
        "API_ERROR" -> stringResource(R.string.journal_reconstruction_error_step, step)
        "CHECKPOINT" -> stringResource(R.string.journal_reconstruction_checkpoint_step, step)
        "UNKNOWN" -> stringResource(R.string.journal_reconstruction_unknown_step)
        else -> title
    }
}

@Composable
private fun ContextEntry.kindLabel(): String = when (kind) {
    "request" -> stringResource(R.string.ctx_request)
    "response_status", "status" -> stringResource(R.string.ctx_status)
    "template" -> stringResource(R.string.ctx_template)
    "variables" -> stringResource(R.string.tavern_sheet_variables)
    "message" -> stringResource(R.string.ctx_input)
    "tool_input" -> stringResource(R.string.ctx_call)
    "tool_result" -> stringResource(R.string.ctx_result)
    "tools", "tool" -> stringResource(R.string.ctx_tools)
    "world_info" -> stringResource(R.string.regex_script_placement_world_info)
    "history" -> stringResource(R.string.ctx_history)
    "prompt" -> stringResource(R.string.assistant_page_system_prompt)
    "acp" -> stringResource(R.string.journal_reconstruction_acp)
    "archive" -> stringResource(R.string.journal_archive_title)
    "reconstruction" -> stringResource(R.string.journal_reconstruction_title)
    "error" -> stringResource(R.string.setting_page_web_server_error)
    "dice" -> stringResource(R.string.dice_result_title)
    else -> kind
}

private fun Context.roleLabel(role: String): String = when (role) {
    "main" -> getString(R.string.journal_main)
    "companion" -> getString(R.string.journal_companion)
    "expert:00000000-0000-0000-0000-000000000000" -> getString(R.string.ctx_worker)
    "compression" -> getString(R.string.journal_compression)
    else -> if (role.startsWith("expert:")) getString(R.string.journal_expert, role.substringAfter(':')) else role
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun JournalHeader(
    records: List<ContextRecord>,
    opened: Boolean,
    locked: Boolean,
    running: Boolean,
    busy: Boolean,
    onExpand: () -> Unit,
    onLock: () -> Unit,
    onRemove: () -> Unit,
) {
    val context = LocalContext.current
    val warning = when {
        records.any { it.source == "agy" } -> R.string.journal_cli_missing
        records.any { it.failed } -> R.string.journal_missing
        else -> null
    }
    Surface(
        color = if (opened) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(AppSpacing.sm),
        modifier = Modifier.fillMaxWidth().clickable(onClick = onExpand),
    ) {
        Column(Modifier.padding(horizontal = AppSpacing.xs, vertical = AppSpacing.xxs)) {
            Text(
                records.distinctBy { it.role to it.source }.joinToString(" · ") {
                    "${context.roleLabel(it.role)} ${it.source.uppercase()}"
                },
                style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold,
                maxLines = if (opened) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis,
            )
            records.firstNotNullOfOrNull { row -> row.entries.firstOrNull { it.kind == "message" } }?.let { input ->
                Text(input.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (warning != null) {
                Text(stringResource(if (!opened && warning == R.string.journal_cli_missing) R.string.ctx_cli_short else warning), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AppSpacing.xxs),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    journalTime.format(Instant.ofEpochMilli(records.first().createdAt)),
                    style = MaterialTheme.typography.labelSmall,
                )
                if (running) Text(stringResource(R.string.journal_running), style = MaterialTheme.typography.labelSmall)
                TextButton(onClick = onLock, enabled = !busy, contentPadding = actionPadding) {
                    Text(stringResource(if (locked) R.string.book_beats_unlock else R.string.book_beats_lock), style = MaterialTheme.typography.labelSmall)
                }
                TextButton(onClick = onRemove, enabled = !busy && !running && !locked, contentPadding = actionPadding) {
                    Text(stringResource(R.string.delete), style = MaterialTheme.typography.labelSmall)
                }
                Icon(if (opened) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01, null, Modifier.size(16.dp))
            }
        }
    }
}

@Composable
private fun JournalSettings(
    prefs: ContextPreferences,
    busy: Boolean,
    onBack: () -> Unit,
    onClean: () -> Unit,
    onSave: (Boolean, Boolean, Int, Boolean) -> Unit,
) {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(prefs.enabled) }
    var archive by remember { mutableStateOf(prefs.archive) }
    var optedOut by remember { mutableStateOf(prefs.optedOut) }
    var capacity by remember { mutableStateOf(prefs.capacityMiB.toString()) }
    var confirm by remember { mutableStateOf(false) }
    val limit = capacity.toIntOrNull()?.takeIf { it in 1..32768 }

    Column(Modifier.fillMaxWidth().fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(AppSpacing.xs)) {
        Column(
            Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(AppSpacing.xs),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.heightIn(min = 42.dp)) {
                Text(stringResource(R.string.journal_enable), modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Switch(enabled, { enabled = it }, modifier = Modifier.testTag("journal_enable"), enabled = !busy)
            }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.heightIn(min = 42.dp)) {
                Text(stringResource(R.string.journal_archive_enable), modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Switch(enabled && archive, { archive = it }, modifier = Modifier.testTag("journal_archive"), enabled = enabled && !busy)
            }
            if (enabled) Text(
                stringResource(R.string.journal_archive_privacy),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.heightIn(min = 42.dp)) {
                Text(stringResource(R.string.journal_exclude), modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Switch(optedOut, { optedOut = it }, modifier = Modifier.testTag("journal_exclude"), enabled = !busy)
            }
            Text(stringResource(R.string.journal_privacy), style = MaterialTheme.typography.bodySmall)
            HorizontalDivider()
            Text(
                stringResource(R.string.journal_usage, Formatter.formatShortFileSize(context, prefs.usedBytes), prefs.capacityMiB),
                style = MaterialTheme.typography.labelMedium,
            )
            OutlinedTextField(
                value = capacity,
                onValueChange = { capacity = it },
                label = { Text(stringResource(R.string.journal_capacity)) },
                singleLine = true, isError = limit == null, enabled = !busy,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth().testTag("journal_capacity"),
            )
            Text(
                stringResource(R.string.journal_retention),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = onClean, enabled = !busy, contentPadding = actionPadding) {
                Text(stringResource(R.string.journal_clean), color = MaterialTheme.colorScheme.error)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = onBack, enabled = !busy) { Text(stringResource(R.string.cancel)) }
            TextButton(
                enabled = limit != null && !busy,
                onClick = {
                    if (enabled && (!prefs.enabled || archive && !prefs.archive)) confirm = true
                    else if (limit != null) onSave(enabled, optedOut, limit, enabled && archive)
                },
                modifier = Modifier.testTag("journal_save"),
            ) { Text(stringResource(R.string.common_save)) }
        }
    }
    if (confirm && limit != null) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(stringResource(if (prefs.enabled) R.string.journal_archive_enable else R.string.journal_enable)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(AppSpacing.xs)) {
                    Text(stringResource(R.string.journal_privacy))
                    if (archive) {
                        if (!prefs.enabled) Text(stringResource(R.string.journal_archive_enable), style = MaterialTheme.typography.labelLarge)
                        Text(stringResource(R.string.journal_archive_privacy))
                    }
                }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.cancel)) } },
            confirmButton = {
                TextButton(onClick = {
                    confirm = false
                    onSave(enabled, optedOut, limit, archive)
                }, modifier = Modifier.testTag("journal_confirm")) { Text(stringResource(R.string.confirm)) }
            },
        )
    }
}

private enum class ReconstructionField(val key: String, val label: Int?) {
    SYSTEM("systemInstruction", R.string.search_detail_system_prompt),
    TOOLS("tools", R.string.journal_reconstruction_tools),
    CONTENTS("contents", R.string.journal_reconstruction_contents),
    EVIDENCE("evidence", R.string.journal_archive_evidence),
    GAPS("gaps", R.string.journal_reconstruction_gaps),
    PARAMETERS("generationConfig", R.string.media_creation_page_params_title),
    PREDICTIONS("inferredSignatures", R.string.journal_archive_predictions),
    JSON("json", null),
}

private fun Context.reconstructionLabel(code: String): String {
    val label = when (code) {
        "GEN_SYSTEM" -> R.string.journal_archive_gen_system
        "GEN_TOOLS" -> R.string.journal_archive_gen_tools
        "GEN_CONTENTS" -> R.string.journal_archive_gen_contents
        "GEN_SESSION" -> R.string.journal_archive_gen_session
        "GEN_LIMIT" -> R.string.journal_archive_gen_limit
        "STEP_SESSION" -> R.string.journal_archive_step_session
        "STEP_TOOL_IDS" -> R.string.journal_archive_step_tool_ids
        "STEP_SIGNATURE" -> R.string.journal_archive_step_signature
        "STEP_CHECKPOINT" -> R.string.journal_archive_step_checkpoint
        "STEP_CHECKPOINT_RESIZED" -> R.string.journal_archive_step_checkpoint_resized
        "FORK_PREFIX" -> R.string.journal_archive_fork_prefix
        "ARCHIVE_UNAVAILABLE" -> R.string.journal_archive_gap_unavailable
        "ARCHIVE_PARTIAL" -> R.string.journal_archive_gap_partial
        "ARCHIVE_CONFLICT" -> R.string.journal_archive_gap_conflict
        "ARCHIVE_HISTORY" -> R.string.journal_archive_gap_history
        "ARCHIVE_LIMIT" -> R.string.journal_archive_gap_limit
        "UNKNOWN_VERSION", "AGY_VERSION" -> R.string.journal_reconstruction_gap_version
        "AGY_TEMPLATE" -> R.string.journal_reconstruction_gap_template
        "UNSUPPORTED_PROFILE", "AGY_PROFILE" -> R.string.journal_reconstruction_gap_profile
        "AGY_TOOLS" -> R.string.journal_reconstruction_gap_tools
        "AGY_MCP" -> R.string.journal_reconstruction_gap_mcp
        "AGY_RAW" -> R.string.journal_reconstruction_gap_raw
        "MISSING_HISTORY", "HISTORY_GAP" -> R.string.journal_reconstruction_gap_history
        "TRUNCATED_LOG" -> R.string.journal_reconstruction_gap_truncated
        "INCOMPLETE_TURN" -> R.string.journal_reconstruction_gap_turn
        "RECONSTRUCTION_LIMIT" -> R.string.journal_reconstruction_gap_limit
        "MISSING_TRANSCRIPT" -> R.string.journal_reconstruction_gap_transcript
        "UNVERIFIED_SESSION" -> R.string.journal_reconstruction_gap_session
        "STEP_UNKNOWN" -> R.string.journal_reconstruction_gap_step
        "CONTENT_TRUNCATED" -> R.string.journal_reconstruction_gap_content
        "MEDIA_UNKNOWN", "UNAVAILABLE_MEDIA" -> R.string.journal_reconstruction_gap_media
        "TOOL_METADATA" -> R.string.journal_reconstruction_gap_metadata
        "TOOL_RESULT" -> R.string.journal_reconstruction_gap_result
        "SUMMARY_FORMAT" -> R.string.journal_reconstruction_gap_summary
        "SUMMARY_MODEL_CHANGED" -> R.string.journal_reconstruction_gap_model_change
        "AGY_EMPTY_MCP" -> R.string.journal_reconstruction_gap_resources
        "GENERATION_CONFIG" -> R.string.journal_reconstruction_gap_config
        "HISTORY_DISABLED" -> R.string.journal_reconstruction_gap_disabled
        "SIGNATURE_UNKNOWN" -> R.string.journal_reconstruction_gap_signature
        else -> return code
    }
    return "${getString(label)}\n$code"
}

private class JournalDocument(val raw: String, val snapshot: JsonObject?) {
    fun render(context: Context, field: ReconstructionField, compare: Boolean): String? {
        if (snapshot == null || field == ReconstructionField.JSON && !compare) return raw
        val value = when (field) {
            ReconstructionField.JSON -> snapshot
            ReconstructionField.EVIDENCE -> snapshot[field.key] ?: JsonArray(emptyList())
            else -> snapshot[field.key]
        }
        if (value == null || value == JsonNull) return null
        when (field) {
            ReconstructionField.SYSTEM -> {
                val part = (value as? JsonObject)?.arr("parts")?.singleOrNull()
                (part as? JsonObject)?.str("text")?.let { return it }
            }
            ReconstructionField.CONTENTS -> if (value is JsonArray && value.isNotEmpty()) {
                return value.mapIndexed { index, item ->
                    if (item !is JsonObject || item["parts"] !is JsonArray) return@mapIndexed item.toString()
                    val parts = item.arr("parts")
                    val step = (snapshot.arr("contentSteps").getOrNull(index) as? JsonPrimitive)?.intOrNull
                    val origin = step?.let { " · " + context.getString(R.string.journal_archive_origin_step, it) }.orEmpty()
                    parts.mapIndexed { partIndex, part ->
                        val text = (part as? JsonObject)?.takeIf { it.size == 1 }?.str("text")
                            ?: JsonInstantPretty.encodeToString(JsonElement.serializer(), part)
                        val number = if (parts.size == 1) "${index + 1}" else "${index + 1}.${partIndex + 1}"
                        "[$number] ${item.str("role").orEmpty()}$origin\n$text"
                    }.joinToString("\n\n").ifEmpty {
                        item.toString()
                    }
                }.joinToString("\n\n")
            }
            ReconstructionField.EVIDENCE, ReconstructionField.GAPS -> if (value is JsonArray) {
                val sessionId = snapshot.str("sessionId")
                val details = buildList {
                    if (field == ReconstructionField.EVIDENCE) {
                        if (sessionId != null) add(context.getString(R.string.journal_archive_session) + "\n" + sessionId)
                        (snapshot["compressionThreshold"] as? JsonPrimitive)?.intOrNull?.let {
                            add(context.getString(R.string.journal_archive_threshold) + "\n$it tokens")
                        }
                    }
                    value.forEach { add(context.reconstructionLabel((it as? JsonPrimitive)?.content ?: it.toString())) }
                }
                if (details.isNotEmpty()) return details.joinToString("\n\n")
                return context.getString(when {
                    field == ReconstructionField.EVIDENCE -> R.string.journal_archive_none
                    sessionId != null -> R.string.journal_archive_unverified
                    else -> R.string.journal_reconstruction_gap_unverified
                })
            }
            ReconstructionField.PREDICTIONS -> if (value is JsonArray && value.isEmpty()) return null
            ReconstructionField.TOOLS, ReconstructionField.PARAMETERS, ReconstructionField.JSON -> Unit
        }
        return JsonInstantPretty.encodeToString(JsonElement.serializer(), value)
    }
}

@Composable
private fun EntryCaption(selected: SelectedEntry, prefix: String = "") {
    Row(horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs), verticalAlignment = Alignment.CenterVertically) {
        Text(
            prefix + LocalContext.current.roleLabel(selected.role),
            modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary,
        )
        Text(
            journalTime.format(Instant.ofEpochMilli(selected.createdAt)),
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun JournalText(
    conversationId: Uuid,
    selected: SelectedEntry,
    baseline: SelectedEntry?,
    query: String,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val selection = listOfNotNull(baseline, selected)
    val experimental = selection.any { it.entry.kind == "reconstruction" }
    val archive = selection.any { it.entry.kind == "archive" }
    val reconstruct = selection.all { it.entry.kind == "reconstruction" }
    val identical = baseline?.entry?.digest == selected.entry.digest
    var find by remember { mutableStateOf(query) }
    var documents by remember { mutableStateOf<List<JournalDocument>?>(null) }
    var error by remember { mutableStateOf(false) }
    LaunchedEffect(selected, baseline) {
        if (identical) return@LaunchedEffect
        try {
            documents = withContext(Dispatchers.Default) {
                selection.map { choice ->
                    val raw = checkNotNull(ContextJournal.read(conversationId, choice.entry.sequence))
                    val data = if (reconstruct) runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() else null
                    JournalDocument(raw, data?.takeIf { it["contents"] is JsonArray && it["gaps"] is JsonArray })
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            error = true
        }
    }
    val loaded = documents
    val browsable = loaded != null && loaded.all { it.snapshot != null }
    var field by remember(loaded) {
        val snapshot = loaded?.singleOrNull()?.snapshot
        mutableStateOf(when {
            snapshot == null || query.isNotBlank() -> ReconstructionField.JSON
            snapshot["stepIndex"] == JsonNull -> ReconstructionField.GAPS
            snapshot["systemInstruction"] is JsonObject -> ReconstructionField.SYSTEM
            snapshot.arr("gaps").isNotEmpty() -> ReconstructionField.GAPS
            else -> ReconstructionField.CONTENTS
        })
    }
    val unavailable = stringResource(R.string.journal_reconstruction_unavailable)
    val same = stringResource(R.string.journal_reconstruction_identical)
    var content by remember(loaded, field) { mutableStateOf<String?>(null) }
    var notice by remember(loaded, field) { mutableStateOf<String?>(null) }
    LaunchedEffect(loaded, field) {
        if (loaded == null) return@LaunchedEffect
        try {
            val result = withContext(Dispatchers.Default) {
                val section = if (browsable) field else ReconstructionField.JSON
                val values = loaded.map { it.render(context, section, baseline != null) }
                when {
                    values.all { it == null } -> null to unavailable
                    baseline == null -> values.single() to null
                    values.first() == values.last() -> {
                        val originals = loaded.map { document ->
                            if (section == ReconstructionField.JSON) document.raw
                            else document.snapshot?.get(section.key).toString()
                        }
                        if (originals.first() == originals.last()) null to same
                        else compareSteps(originals.first(), originals.last()) to null
                    }
                    else -> compareSteps(values.first() ?: unavailable, values.last() ?: unavailable) to null
                }
            }
            content = result.first
            notice = result.second
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            error = true
        }
    }
    val body = content
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = onBack, contentPadding = actionPadding) { Text(stringResource(R.string.back)) }
        Column(Modifier.weight(1f)) {
            selection.forEachIndexed { index, choice ->
                val prefix = if (baseline == null) "" else if (index == 0) "− " else "+ "
                EntryCaption(choice, prefix)
                val item = choice.entry
                Text(
                    if (item.kind == "reconstruction") "#${item.sequence} · ${item.displayTitle()}"
                    else "#${item.sequence} ${item.kindLabel()} · ${item.displayTitle()}",
                    style = MaterialTheme.typography.labelMedium, maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                val snapshot = loaded?.get(index)?.snapshot
                val attempt = (snapshot?.get("attempt") as? JsonPrimitive)?.intOrNull?.let {
                    stringResource(R.string.journal_reconstruction_attempt, it)
                }
                Text(
                    listOfNotNull(attempt, item.source.ifBlank { item.kind }, snapshot?.str("model")).joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall, maxLines = if (attempt == null) 1 else 2, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        TextButton(
            enabled = body != null && body.length <= COPY_ALL_CHARS,
            onClick = { body?.let { context.writeClipboardText(it) } },
            contentPadding = actionPadding,
        ) {
            Text(stringResource(R.string.copy_all), style = MaterialTheme.typography.labelMedium)
        }
    }
    if (experimental || archive) {
        val hasEvidence = loaded?.any { document ->
            document.snapshot?.let { it.arr("evidence").isNotEmpty() || "sessionId" in it || "compressionThreshold" in it } == true
        } == true
        val disclosure = when {
            archive -> stringResource(R.string.journal_archive_notice)
            field == ReconstructionField.PREDICTIONS -> stringResource(R.string.journal_archive_prediction_notice)
            hasEvidence -> stringResource(R.string.journal_archive_rebuilt)
            else -> stringResource(R.string.journal_reconstruction_notice)
        }
        Text(
            (if (experimental) stringResource(R.string.journal_reconstruction_title) + "  " else "") +
                disclosure + " " + stringResource(R.string.journal_cli_missing),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (browsable) {
        FlowRow(
            maxItemsInEachRow = 3,
            horizontalArrangement = Arrangement.spacedBy(AppSpacing.xxs),
            verticalArrangement = Arrangement.spacedBy(AppSpacing.xxs),
        ) {
            for (option in ReconstructionField.entries) {
                val missing = loaded.all { (it.snapshot?.get(option.key) ?: JsonNull) == JsonNull }
                if (option == ReconstructionField.PREDICTIONS && loaded.all { it.snapshot?.arr(option.key).isNullOrEmpty() }) continue
                if (missing && option == ReconstructionField.PARAMETERS) continue
                val suffix = when {
                    option == ReconstructionField.JSON || option == ReconstructionField.EVIDENCE -> ""
                    missing -> " · —"
                    option == ReconstructionField.GAPS && baseline == null ->
                        loaded.single().snapshot?.arr("gaps")?.size?.takeIf { it > 0 }?.let { " · $it" }.orEmpty()
                    else -> ""
                }
                CliChoiceChip(
                    label = (option.label?.let { stringResource(it) } ?: "JSON") + suffix,
                    selected = field == option,
                    onClick = { field = option },
                    modifier = Modifier.weight(1f).testTag("journal_${option.key}"),
                )
            }
        }
    } else if (reconstruct && loaded != null) {
        Text(stringResource(R.string.journal_reconstruction_invalid), style = MaterialTheme.typography.bodySmall)
    }
    when {
        error -> Text(stringResource(R.string.journal_missing), color = MaterialTheme.colorScheme.error)
        identical -> Text(if (experimental) same else stringResource(R.string.journal_identical), style = MaterialTheme.typography.bodySmall)
        notice != null -> Text(notice.orEmpty(), style = MaterialTheme.typography.bodySmall)
        else -> JournalContent(body.orEmpty(), find, loading = body == null) { find = it }
    }
}

@Composable
private fun JournalContent(body: String, query: String, loading: Boolean, onQuery: (String) -> Unit) {
    val context = LocalContext.current
    val state = rememberLazyListState()
    var index by remember(body, query) { mutableIntStateOf(0) }
    var matches by remember(body, query) { mutableStateOf(IntArray(0)) }
    LaunchedEffect(body, query) {
        if (query.isBlank()) return@LaunchedEffect
        delay(150)
        matches = withContext(Dispatchers.Default) { workspaceFindMatches(body, query, caseSensitive = false) }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = query, onValueChange = onQuery, singleLine = true,
            placeholder = { Text(stringResource(R.string.workspace_find_hint), style = MaterialTheme.typography.bodySmall) },
            textStyle = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f).testTag("journal_find"),
        )
        if (query.isNotBlank()) {
            Text(
                if (matches.isEmpty()) stringResource(R.string.workspace_find_none)
                else stringResource(R.string.workspace_find_count, index + 1, matches.size) +
                    if (matches.size == WORKSPACE_FIND_LIMIT) "+" else "",
                style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(start = AppSpacing.xs),
            )
            IconButton(onClick = { index = (index - 1).mod(matches.size) }, enabled = matches.isNotEmpty()) {
                Icon(HugeIcons.ArrowUp01, stringResource(R.string.chat_find_previous), Modifier.size(20.dp))
            }
            IconButton(onClick = { index = (index + 1).mod(matches.size) }, enabled = matches.isNotEmpty()) {
                Icon(HugeIcons.ArrowDown01, stringResource(R.string.chat_find_next), Modifier.size(20.dp))
            }
        }
    }
    if (loading) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    fun boundary(index: Int): Int {
        val offset = (index * TEXT_CHARS).coerceAtMost(body.length)
        return if (offset in 1 until body.length && body[offset].isLowSurrogate()) offset - 1 else offset
    }
    val hit = matches.getOrNull(index)
    val target = if (hit == null) 0 else {
        val page = hit / TEXT_CHARS
        if (hit >= boundary(page + 1)) page + 1 else page
    }
    var lineTop by remember(body, hit) { mutableIntStateOf(0) }
    LaunchedEffect(body, hit, lineTop) { state.scrollToItem(target, lineTop) }
    val highlight = query.takeIf { it.isNotBlank() }?.let {
        it to SpanStyle(background = MaterialTheme.colorScheme.tertiaryContainer, color = MaterialTheme.colorScheme.onTertiaryContainer)
    }
    val selectedStyle = SpanStyle(background = MaterialTheme.colorScheme.primary, color = MaterialTheme.colorScheme.onPrimary)
    val count = ((body.length + TEXT_CHARS - 1) / TEXT_CHARS).coerceAtLeast(1)
    LazyColumn(
        Modifier.fillMaxWidth().fillMaxHeight().testTag("journal_text"),
        state = state,
        verticalArrangement = Arrangement.spacedBy(AppSpacing.xxs),
    ) {
        items(count) { i ->
            val start = boundary(i)
            val part = remember(i, body) { body.substring(start, boundary(i + 1)) }
            var layout by remember(part) { mutableStateOf<TextLayoutResult?>(null) }
            if (hit != null && i == target) {
                LaunchedEffect(hit, layout) {
                    val result = layout ?: return@LaunchedEffect
                    lineTop = result.getLineTop(result.getLineForOffset(hit - start)).toInt()
                }
            }
            if (count > 1) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "${i + 1} / $count" + if (body.length > COPY_ALL_CHARS) " · " + stringResource(R.string.journal_reconstruction_chunk_copy) else "",
                        style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { context.writeClipboardText(part) }, contentPadding = actionPadding) {
                        Text(stringResource(R.string.copy), style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            SelectionContainer {
                Text(
                    remember(part, highlight, hit, selectedStyle) {
                        val marked = AnnotatedString(part).withFindHighlight(highlight)
                        if (hit != null && hit < start + part.length && hit + query.length > start) {
                            AnnotatedString.Builder(marked).apply {
                                addStyle(selectedStyle, (hit - start).coerceAtLeast(0), (hit + query.length - start).coerceAtMost(part.length))
                            }.toAnnotatedString()
                        } else marked
                    },
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    onTextLayout = { layout = it },
                )
            }
        }
    }
}

private const val TEXT_CHARS = 4096
private const val COPY_ALL_CHARS = 200_000

private fun compareSteps(before: String, after: String): String {
    // Avoid a quadratic line diff on huge payloads. JSON is often a single long line.
    if (before.length + after.length < 180_000 &&
        before.count { it == '\n' } in 1..800 && after.count { it == '\n' } in 1..800
    ) {
        generateUnifiedDiff(before, after, "context")?.let { return it }
    }
    var start = 0
    val size = minOf(before.length, after.length)
    while (start < size && before[start] == after[start]) start++
    if (start > 0 && before[start - 1].isHighSurrogate()) start--
    var end = 0
    while (end < size - start && before[before.lastIndex - end] == after[after.lastIndex - end]) end++
    if (end > 0 && before[before.length - end].isLowSurrogate()) end--
    return buildString {
        appendLine("@@ -${start + 1},${before.length - end - start} +${start + 1},${after.length - end - start} @@")
        append("− ").append(before, start, before.length - end).appendLine()
        append("+ ").append(after, start, after.length - end)
    }
}
