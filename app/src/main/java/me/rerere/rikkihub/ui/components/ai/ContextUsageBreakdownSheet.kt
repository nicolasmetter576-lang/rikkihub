package me.rerere.rikkihub.ui.components.ai

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import me.rerere.rikkihub.ui.components.ui.Checkbox
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import me.rerere.rikkihub.R
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.service.ContextEdit
import me.rerere.rikkihub.service.ContextMeter
import me.rerere.rikkihub.service.ContextPolicy
import me.rerere.rikkihub.service.ContextPreview
import me.rerere.rikkihub.service.ContextSection
import me.rerere.rikkihub.service.ContextUsageBreakdown
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.utils.formatNumber
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

private data class BreakdownSegment(
    val color: Color,
    val label: String,
    val tokens: Int,
)

@Composable
internal fun ContextUsageBreakdownSheet(
    conversationId: Uuid,
    turnBusy: Boolean,
    freehandAgy: Boolean,
    canCompact: Boolean,
    onAgySummary: () -> Unit,
    role: String,
    roles: Map<String, String>,
    onRole: (String) -> Unit,
    onOpenRecords: () -> Unit,
    onSource: (ContextSection) -> Unit,
    onLoad: suspend () -> ContextPreview,
    onStats: suspend () -> ContextUsageBreakdown,
    onSave: suspend (ContextEdit) -> Unit,
    onSend: (suspend (String) -> Unit)?,
    onDismiss: () -> Unit,
    onOpenCompress: (() -> Unit)?,
) {
    val chat = koinInject<ChatService>()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    var mode by remember(role) { mutableIntStateOf(0) }
    var preview by remember(role, refresh) { mutableStateOf<ContextPreview?>(null) }
    var stats by remember(role, refresh) { mutableStateOf<ContextUsageBreakdown?>(null) }
    var fault by remember(role, refresh) { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    fun changeMemory(update: suspend (Uuid) -> Unit) {
        if (busy || turnBusy) return
        busy = true
        scope.launch {
            try {
                update(conversationId)
                refresh++
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                fault = context.getString(R.string.context_preview_stale)
            } finally {
                busy = false
            }
        }
    }
    var picking by remember { mutableStateOf(false) }
    var search by remember(role) { mutableStateOf("") }
    var focus by remember(role) { mutableStateOf<String?>(null) }
    val list = rememberLazyListState()
    LaunchedEffect(role, refresh) {
        try {
            preview = onLoad()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            fault = context.getString(R.string.ctx_unavailable)
        }
    }
    LaunchedEffect(mode, role, refresh) {
        list.scrollToItem(0)
        if (mode == 3 && stats == null) {
            try {
                stats = onStats()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                fault = context.getString(R.string.ctx_unavailable)
            }
        }
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(0.86f).padding(horizontal = 12.dp).imePadding()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.chat_page_context_breakdown_title), fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                Box(Modifier.weight(1f)) {
                    TextButton(onClick = { picking = true }, enabled = !busy) {
                        Text((roles[role] ?: role) + " ▾", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    DropdownMenu(expanded = picking, onDismissRequest = { picking = false }) {
                        roles.forEach { (key, label) ->
                            DropdownMenuItem(text = { Text(label) }, onClick = { picking = false; onRole(key) })
                        }
                    }
                }
                TextButton(onClick = { refresh++ }, enabled = !busy) { Text(stringResource(R.string.cli_agy_refresh)) }
            }
            fault?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            val data = preview
            if (data == null) {
                if (fault == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                return@Column
            }
            val managed = role == "main" && data.cli && freehandAgy
            val meter = data.meter
            if (!role.startsWith("expert:")) {
                Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth().testTag("context_inspector_meter")) {
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(meter.preciseText(), fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                        ContextScale(meter)
                        Text(if (managed) stringResource(R.string.freehand_agy_context) else meter.thresholdText(), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                        if (meter.basis == "model") Text(stringResource(R.string.ctx_estimate), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            val tabs = buildList {
                add(0 to R.string.ctx_order)
                add(1 to R.string.ctx_sources)
                add(2 to R.string.ctx_edit)
                if (!data.cli && onOpenCompress != null) add(3 to R.string.ctx_stats)
                if (data.sections.any { it.omitted != null }) add(4 to R.string.wc_unused)
            }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                tabs.forEach { (index, label) ->
                    TextButton(onClick = { mode = index; focus = null }, enabled = !busy,
                        contentPadding = PaddingValues(horizontal = 10.dp),
                        modifier = Modifier.testTag("context_inspect_tab_$index")) {
                        Text(stringResource(label), fontSize = 13.sp, fontWeight = if (mode == index) FontWeight.Bold else FontWeight.Normal,
                            color = if (mode == index) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            when (mode) {
                2 -> key(data) {
                    ContextAdjustment(data, roles, focus, busy) { edit ->
                        if (busy) return@ContextAdjustment
                        busy = true
                        scope.launch {
                            try {
                                onSave(edit)
                                refresh++
                                mode = 0
                                focus = null
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                fault = context.getString(R.string.context_preview_stale)
                            } finally {
                                busy = false
                            }
                        }
                    }
                }
                3 -> Column(Modifier.verticalScroll(rememberScrollState())) {
                    val result = stats
                    if (result != null && onOpenCompress != null) BreakdownContent(result, onOpenCompress)
                    else if (fault == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                else -> {
                    val ordered = remember(data, mode, search) {
                        val filtered = data.sections.filter {
                            val visible = when (mode) {
                                4 -> it.omitted != null
                                0 -> it.omitted == null && it.kind !in setOf("template", "variables", "world_info", "tool_group")
                                else -> it.omitted == null
                            }
                            visible && (search.isBlank() || it.title.contains(search, true) ||
                                it.omitted == null && it.text.contains(search, true) || it.source.contains(search, true))
                        }
                        if (mode == 0) filtered else filtered.map { if (it.omitted != null) it.copy(text = "") else it }.sortedBy { it.kind }
                    }
                    OutlinedTextField(value = search, onValueChange = { search = it },
                        placeholder = { Text(stringResource(R.string.journal_search), fontSize = 13.sp) },
                        singleLine = true, modifier = Modifier.fillMaxWidth())
                    LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list, contentPadding = PaddingValues(vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        if (mode == 0 && search.isBlank()) {
                            data.freehand?.let { memory ->
                                item {
                                    FreehandWorkingMemory(
                                        memory = memory,
                                        busy = busy || turnBusy,
                                        onUndo = { changeMemory { chat.undoFreehandMemory(it) } },
                                        onRestore = { changeMemory { chat.restoreFreehandOriginalMemory(it) } },
                                    )
                                }
                            }
                            if (managed) item {
                                FreehandAgyContext(
                                    busy = busy || turnBusy,
                                    onCompact = onOpenCompress.takeIf { canCompact },
                                    onSummary = onAgySummary,
                                )
                            }
                        }
                        item {
                            if (data.cli) {
                                TextButton(
                                    onClick = onOpenRecords,
                                    enabled = !busy,
                                    contentPadding = PaddingValues(horizontal = AppSpacing.xs),
                                    modifier = Modifier.testTag("context_reconstruction_records"),
                                ) {
                                    Text(stringResource(R.string.journal_reconstruction_open), style = MaterialTheme.typography.labelMedium)
                                }
                            }
                            if (data.rebuild) Text(stringResource(R.string.ctx_rebuild), style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary)
                        }
                        itemsIndexed(ordered) { index, section ->
                            if (mode == 1 && ordered.getOrNull(index - 1)?.kind != section.kind) {
                                Text(section.groupLabel(), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(top = 6.dp, bottom = 4.dp))
                            }
                            key(section) {
                                SectionCard(section, index + 1, onSource) {
                                    focus = section.messageId
                                    mode = 2
                                }
                            }
                        }
                    }
                    if (onSend != null && data.token != null) {
                        Text(stringResource(R.string.ctx_send_hint), style = MaterialTheme.typography.bodySmall)
                    }
                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                        if (!managed && onOpenCompress != null) TextButton(onClick = onOpenCompress, enabled = !busy, modifier = Modifier.testTag("context_breakdown_open_compress")) {
                            Text(stringResource(R.string.chat_page_compress_context))
                        }
                        if (onSend != null && data.token != null) {
                            FilledTonalButton(onClick = {
                                if (!busy) {
                                    busy = true
                                    scope.launch {
                                        try {
                                            onSend(data.token)
                                        } catch (cancel: CancellationException) {
                                            throw cancel
                                        } catch (_: Exception) {
                                            fault = context.getString(R.string.context_preview_stale)
                                        } finally {
                                            busy = false
                                        }
                                    }
                                }
                            }, enabled = !busy, modifier = Modifier.testTag("context_send_preview")) { Text(stringResource(R.string.ctx_send)) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ContextSection.groupLabel() = when (kind) {
    "history" -> stringResource(R.string.ctx_history)
    "template", "variables" -> stringResource(R.string.ctx_templates)
    "tools", "tool" -> stringResource(R.string.ctx_tools)
    "tool_group" -> stringResource(R.string.ctx_tool_group)
    "draft" -> stringResource(R.string.ctx_draft)
    "checkpoint" -> stringResource(R.string.journal_compression)
    "prompt", "system" -> stringResource(R.string.assistant_page_system_prompt)
    "world_info" -> stringResource(R.string.regex_script_placement_world_info)
    "dice" -> stringResource(R.string.dice_result_title)
    "error" -> stringResource(R.string.ctx_unavailable)
    else -> kind
}

@Composable
internal fun ContextSection.omissionLabel(): String? = when (omitted) {
    null -> null
    "invalidated" -> stringResource(R.string.ctx_invalidated)
    "reference" -> stringResource(R.string.ctx_reference)
    "disabled" -> stringResource(R.string.ctx_disabled)
    "duplicate" -> stringResource(R.string.ctx_duplicate)
    "retained" -> stringResource(R.string.ctx_retained)
    "unavailable" -> stringResource(R.string.ctx_unavailable)
    "history" -> stringResource(R.string.ctx_omitted)
    "trigger" -> stringResource(R.string.ctx_reason_trigger)
    "character" -> stringResource(R.string.ctx_reason_character)
    "delay" -> stringResource(R.string.ctx_reason_delay)
    "cooldown" -> stringResource(R.string.ctx_reason_cooldown)
    "recursion" -> stringResource(R.string.ctx_reason_recursion)
    "decorator" -> stringResource(R.string.ctx_reason_decorator)
    "keyword" -> stringResource(R.string.ctx_reason_keyword)
    "secondary" -> stringResource(R.string.ctx_reason_secondary)
    "group" -> stringResource(R.string.ctx_reason_group)
    "overridden" -> stringResource(R.string.ctx_reason_overridden)
    "probability" -> stringResource(R.string.ctx_reason_probability)
    "dry_run" -> stringResource(R.string.ctx_reason_dry_run)
    "budget" -> stringResource(R.string.ctx_reason_budget)
    "empty" -> stringResource(R.string.ctx_reason_empty)
    "outlet" -> stringResource(R.string.ctx_reason_outlet)
    "position" -> stringResource(R.string.ctx_reason_position)
    "resume_run_id" -> stringResource(R.string.ctx_reason_resume_run_id)
    "pending" -> stringResource(R.string.ctx_reason_pending)
    "limit" -> stringResource(R.string.ctx_reason_limit)
    "checkpoint" -> stringResource(R.string.ctx_reason_checkpoint)
    "excluded" -> stringResource(if (kind == "tool_group") R.string.ctx_tool_group_excluded else R.string.ctx_reason_excluded)
    else -> stringResource(R.string.ctx_omitted) + " · " + omitted
}

@Composable
private fun SectionCard(section: ContextSection, index: Int, onSource: (ContextSection) -> Unit, onEdit: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    val status = section.omissionLabel()
    val delivery = when (section.delivery) {
        "WORKSPACE_AGENT_FILE" -> stringResource(R.string.ctx_delivery_workspace_agent_file)
        "AGENT_MD_BODY" -> stringResource(R.string.ctx_delivery_agent_md_body)
        "SYSTEM_PROMPT_APPEND" -> stringResource(R.string.ctx_delivery_system_prompt_append)
        "SESSION_START" -> stringResource(R.string.ctx_delivery_session_start)
        "USER_PROMPT_BLOCK" -> stringResource(R.string.ctx_delivery_user_prompt_block)
        else -> section.delivery
    }
    Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Column(Modifier.fillMaxWidth().clickable { open = !open }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val label = when (section.kind) {
                        "tool_group" -> stringResource(R.string.ctx_tool_group) + " · "
                        "template" -> stringResource(R.string.ctx_template) + " · "
                        "variables" -> stringResource(R.string.tavern_sheet_variables) + " · "
                        "draft" -> stringResource(R.string.ctx_draft) + " · "
                        else -> ""
                    }
                    Text("$index  " + label + section.title, Modifier.weight(1f), fontSize = 13.sp,
                        fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (section.tokens != null) Text("≈ ${section.tokens.formatNumber()}", style = MaterialTheme.typography.labelSmall)
                    Text(if (open) "  ▴" else "  ▾", color = MaterialTheme.colorScheme.primary)
                }
                if (section.source.isNotBlank() && section.source != section.title) {
                    Text(section.source, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary)
                }
                if (delivery != null) Text(delivery, style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (status != null) Text(status, style = MaterialTheme.typography.labelSmall,
                    color = if (section.omitted == "reference") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                if (!open) Text(section.text.take(320), maxLines = 2, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (open) {
                var page by remember { mutableIntStateOf(0) }
                val offset = page * 4096
                val end = minOf(offset + 4096, section.text.length)
                fun boundary(i: Int) = if (section.text.getOrNull(i)?.isLowSurrogate() == true) i - 1 else i
                SelectionContainer { Text(section.text.substring(boundary(offset), boundary(end)),
                    style = MaterialTheme.typography.bodySmall) }
                Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                    if (section.text.length > 4096) {
                        TextButton(onClick = { page-- }, enabled = page > 0) { Text("‹") }
                        Text("${page + 1} / ${(section.text.length + 4095) / 4096}", fontSize = 12.sp)
                        TextButton(onClick = { page++ }, enabled = end < section.text.length) { Text("›") }
                    }
                    if (section.origin != null || section.messageId != null) {
                        TextButton(onClick = { onSource(section) }) { Text(stringResource(R.string.ctx_source)) }
                    }
                    if (section.kind != "draft") TextButton(onClick = onEdit) { Text(stringResource(R.string.ctx_edit)) }
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.ContextAdjustment(
    data: ContextPreview,
    roles: Map<String, String>,
    focus: String?,
    busy: Boolean,
    onSave: (ContextEdit) -> Unit,
) {
    val history = remember(data, focus) {
        val sections = data.sections.filter { it.messageId != null }.distinctBy { it.messageId }
        val groups = sections.filter { it.kind == "tool_group" }.groupBy { it.messageId?.substringBefore("/tool/") }
        sections.filterNot { it.kind == "tool_group" }.flatMap { parent ->
            listOf(parent) + groups[parent.messageId].orEmpty()
        }.sortedByDescending { it.messageId == focus }
    }
    var edited by remember { mutableStateOf(data.policy) }
    var also by remember { mutableStateOf(emptySet<String>()) }
    var variables by remember { mutableStateOf(edited.variables.toString()) }
    var hint by remember { mutableStateOf(edited.compressionHint?.toString().orEmpty()) }
    var filter by remember { mutableStateOf("") }
    val parsed = remember(variables) { runCatching { Json.parseToJsonElement(variables) as? JsonObject }.getOrNull() }
    val valid = parsed != null && (hint.isBlank() || (hint.toIntOrNull() ?: 0) > 0)
    val next = edited.copy(variables = parsed ?: edited.variables, compressionHint = hint.toIntOrNull())
    LazyColumn(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        item {
            Text(stringResource(R.string.ctx_policy), style = MaterialTheme.typography.bodySmall)
            if (focus == null) {
                CheckLine(stringResource(R.string.ctx_prompt), edited.prompt != null) { on ->
                    edited = edited.copy(prompt = if (on) data.sections.firstOrNull { it.source == "main" }?.text.orEmpty() else null)
                }
                edited.prompt?.let { prompt ->
                    OutlinedTextField(value = prompt, onValueChange = { edited = edited.copy(prompt = it) },
                        label = { Text(stringResource(R.string.assistant_page_system_prompt)) }, maxLines = 7, modifier = Modifier.fillMaxWidth())
                }
                OutlinedTextField(value = variables, onValueChange = { variables = it }, isError = parsed == null,
                    label = { Text(stringResource(R.string.ctx_vars)) }, maxLines = 5, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = hint, onValueChange = { hint = it }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    label = { Text(stringResource(R.string.ctx_hint), fontSize = 12.sp) }, modifier = Modifier.fillMaxWidth())
                if (!valid) Text(stringResource(R.string.ctx_invalid), color = MaterialTheme.colorScheme.error)
            }
        }
        if (focus == null && data.tools.isNotEmpty()) {
            item {
                Text(stringResource(R.string.ctx_tools) + " · " + data.tools.size, style = MaterialTheme.typography.labelLarge)
                OutlinedTextField(value = filter, onValueChange = { filter = it }, singleLine = true,
                    placeholder = { Text(stringResource(R.string.ctx_tools), fontSize = 13.sp) }, modifier = Modifier.fillMaxWidth())
            }
            items(data.tools.filter { it.contains(filter, true) }) { tool ->
                CheckLine(tool, tool !in edited.disabledTools) { on ->
                    edited = edited.copy(disabledTools = if (on) edited.disabledTools - tool else edited.disabledTools + tool)
                }
            }
        }
        if (history.isNotEmpty()) {
            item { Text(stringResource(R.string.ctx_history), style = MaterialTheme.typography.labelLarge) }
            items(history, key = { checkNotNull(it.messageId) }) { section ->
                val id = checkNotNull(section.messageId)
                val off = id in edited.excluded
                val group = section.kind == "tool_group"
                val parentOff = group && id.substringBefore("/tool/") in edited.excluded
                var shown by remember { mutableStateOf(id == focus) }
                Surface(modifier = if (group) Modifier.padding(start = 12.dp) else Modifier,
                    color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(10.dp)) {
                    Column(Modifier.fillMaxWidth().padding(8.dp)) {
                        if (group) Text(stringResource(R.string.ctx_tool_group) + " · " + section.source,
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                        Text(section.title + " · " + section.text.take(if (shown) 480 else 120), Modifier.fillMaxWidth().clickable { shown = !shown },
                            style = MaterialTheme.typography.bodySmall, maxLines = if (shown) 6 else 2, overflow = TextOverflow.Ellipsis)
                        val label = if (parentOff) R.string.ctx_reason_excluded else if (group) R.string.ctx_exclude_tool_group else R.string.ctx_exclude
                        CheckLine(stringResource(label), off || parentOff, enabled = !parentOff) { checked ->
                            edited = edited.copy(excluded = if (checked) edited.excluded + id else edited.excluded - id)
                        }
                        if (!group && !off && (shown || id in edited.corrections)) {
                            OutlinedTextField(value = edited.corrections[id].orEmpty(), onValueChange = { text ->
                                edited = edited.copy(corrections = if (text.isEmpty()) edited.corrections - id else edited.corrections + (id to text))
                            }, label = { Text(stringResource(R.string.ctx_correction)) }, maxLines = 4, modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            }
        }
        if (roles.size > 1) {
            item { Text(stringResource(R.string.ctx_link), style = MaterialTheme.typography.labelLarge) }
            items(roles.keys.filterNot { it == data.role }) { other ->
                CheckLine(roles.getValue(other), other in also) { on -> also = if (on) also + other else also - other }
            }
        }
    }
    if (next != data.policy) {
        Text(stringResource(R.string.work_rebuild), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(onClick = { edited = ContextPolicy(temporary = data.policy.temporary); variables = "{}"; hint = ""; also = emptySet() }, enabled = !busy) {
            Text(stringResource(R.string.ctx_reset))
        }
        FilledTonalButton(onClick = { onSave(ContextEdit(data.role, next, data.policy, also)) },
            enabled = valid && next != data.policy && !busy, modifier = Modifier.testTag("context_apply")) {
            Text(stringResource(R.string.ctx_apply))
        }
    }
}

@Composable
private fun CheckLine(label: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 36.dp).clickable(enabled = enabled) { onChange(!checked) },
        verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled, modifier = Modifier.size(24.dp))
    }
}

@Composable
private fun ContextMeter.preciseText(): String {
    val count = used?.let { java.text.NumberFormat.getIntegerInstance().format(it) } ?: stringResource(R.string.ctx_pending)
    return if (window != null) "$count / ${java.text.NumberFormat.getIntegerInstance().format(window)}" else count
}

@Composable
internal fun ContextMeter.usageText(): String {
    val count = used?.formatNumber()?.let { if (estimated) "≈ $it" else it } ?: stringResource(R.string.ctx_pending)
    return if (window != null) "$count / ${window.formatNumber()}" else count
}

@Composable
internal fun ContextMeter.thresholdText(): String = when (basis) {
    "manual" -> stringResource(R.string.ctx_manual, threshold?.formatNumber().orEmpty())
    "notify" -> stringResource(R.string.ctx_notify, threshold?.formatNumber().orEmpty())
    "off" -> stringResource(R.string.ctx_off)
    "unknown" -> stringResource(R.string.ctx_unknown)
    else -> stringResource(R.string.ctx_point, threshold?.formatNumber().orEmpty())
}

@Composable
internal fun ContextScale(meter: ContextMeter) {
    val window = meter.window?.takeIf { it > 0 } ?: return
    val accent = MaterialTheme.colorScheme.primary
    val base = MaterialTheme.colorScheme.outlineVariant
    val mark = MaterialTheme.colorScheme.tertiary
    Canvas(Modifier.fillMaxWidth().height(8.dp)) {
        val mid = size.height / 2
        val used = (meter.used ?: 0).toFloat() / window
        drawLine(base, Offset(0f, mid), Offset(size.width, mid), 3.dp.toPx(), cap = StrokeCap.Round)
        if (used > 0f) drawLine(accent, Offset(0f, mid), Offset(size.width * used.coerceAtMost(1f), mid),
            3.dp.toPx(), cap = StrokeCap.Round)
        meter.threshold?.takeIf { it in 1..window }?.let {
            val x = size.width * it / window
            drawLine(mark, Offset(x, 0f), Offset(x, size.height), 2.dp.toPx(), cap = StrokeCap.Round)
        }
    }
}

@Composable
private fun BreakdownContent(
    breakdown: ContextUsageBreakdown,
    onOpenCompress: () -> Unit,
) {
    val badgeText = when {
        breakdown.totalExact -> stringResource(R.string.chat_page_context_breakdown_exact_badge)
        breakdown.reportedContextTokens != null && breakdown.draftTokens > 0 -> stringResource(
            R.string.chat_page_context_breakdown_exact_plus_draft,
            breakdown.reportedContextTokens.formatNumber(),
            breakdown.draftTokens.formatNumber(),
        )
        else -> stringResource(R.string.chat_page_context_breakdown_estimated_badge)
    }

    val segments = listOf(
        BreakdownSegment(
            color = MaterialTheme.colorScheme.primary,
            label = stringResource(R.string.chat_page_context_breakdown_system),
            tokens = breakdown.systemPromptTokens,
        ),
        BreakdownSegment(
            color = MaterialTheme.colorScheme.secondary,
            label = stringResource(R.string.chat_page_context_breakdown_memory, breakdown.memoryFileCount),
            tokens = breakdown.memoryTokens,
        ),
        BreakdownSegment(
            color = MaterialTheme.colorScheme.tertiary,
            label = stringResource(R.string.chat_page_context_breakdown_lorebook, breakdown.activeLorebookCount),
            tokens = breakdown.lorebookAndTavernTokens,
        ),
        BreakdownSegment(
            color = Color(0xFF00897B),
            label = stringResource(R.string.chat_page_context_breakdown_tools_local, breakdown.toolsLocalCount),
            tokens = breakdown.toolsLocalTokens,
        ),
        BreakdownSegment(
            color = Color(0xFF0288D1),
            label = stringResource(R.string.chat_page_context_breakdown_tools_mcp, breakdown.toolsMcpCount),
            tokens = breakdown.toolsMcpTokens,
        ),
        BreakdownSegment(
            color = Color(0xFF7B1FA2),
            label = stringResource(R.string.chat_page_context_breakdown_tools_skills, breakdown.toolsSkillsCount),
            tokens = breakdown.toolsSkillsTokens,
        ),
        BreakdownSegment(
            color = Color(0xFFEF6C00),
            label = stringResource(R.string.chat_page_context_breakdown_tools_workspace, breakdown.toolsWorkspaceCount),
            tokens = breakdown.toolsWorkspaceTokens,
        ),
        BreakdownSegment(
            color = Color(0xFF5C6BC0),
            label = stringResource(R.string.chat_page_context_breakdown_checkpoint),
            tokens = breakdown.historyCheckpointTokens,
        ),
        BreakdownSegment(
            color = Color(0xFF2E7D32),
            label = stringResource(R.string.chat_page_context_breakdown_history, breakdown.historyMessageCount),
            tokens = breakdown.historyMessagesTokens,
        ),
        BreakdownSegment(
            color = Color(0xFFD81B60),
            label = stringResource(R.string.chat_page_context_breakdown_attachments, breakdown.attachmentCount),
            tokens = breakdown.attachmentsTokens,
        ),
        BreakdownSegment(
            color = Color(0xFFF9A825),
            label = stringResource(R.string.chat_page_context_breakdown_draft),
            tokens = breakdown.draftTokens,
        ),
    )

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("context_breakdown_summary_card"),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = buildString {
                        append(breakdown.totalTokens.formatNumber())
                        breakdown.contextLength?.takeIf { it > 0 }?.let { limit ->
                            append(" / ")
                            append(limit.formatNumber())
                        }
                        append(" tokens")
                    },
                    style = MaterialTheme.typography.bodyLarge.copy(
                        fontSize = 14.5.sp,
                        lineHeight = 19.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    modifier = Modifier.weight(1f),
                )
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = if (breakdown.totalExact) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.secondaryContainer
                    },
                ) {
                    Text(
                        text = badgeText,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (breakdown.totalExact) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        },
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }

            val window = breakdown.contextLength?.takeIf { it > 0 }
            if (window != null) {
                val ratio = (breakdown.totalTokens.toFloat() / window).coerceIn(0f, 1f)
                LinearProgressIndicator(
                    progress = { ratio },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp)),
                )
            }

            val positiveSegments = segments.filter { it.tokens > 0 }
            if (positiveSegments.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(10.dp)
                        .clip(RoundedCornerShape(5.dp)),
                ) {
                    positiveSegments.forEach { segment ->
                        Box(
                            modifier = Modifier
                                .weight(segment.tokens.toFloat())
                                .fillMaxHeight()
                                .background(segment.color),
                        )
                    }
                }
            }

            Text(
                text = stringResource(
                    R.string.chat_page_context_breakdown_note,
                    breakdown.estimatedTotalTokens.formatNumber(),
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        val totalEst = breakdown.estimatedTotalTokens.coerceAtLeast(1)
        segments.forEachIndexed { index, segment ->
            val hideZeroOptional = index >= segments.size - 1 && segment.tokens == 0
            if (hideZeroOptional) return@forEachIndexed
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(segment.color),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = segment.label,
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.5.sp, lineHeight = 18.sp),
                    modifier = Modifier.weight(1f),
                )
                val pct = (segment.tokens * 100f / totalEst)
                Text(
                    text = if (segment.tokens > 0) {
                        "${segment.tokens.formatNumber()} (${"%.1f".format(pct)}%)"
                    } else {
                        "0"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = if (segment.tokens > 0) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            if (index == 2 || index == 6) {
                HorizontalDivider(modifier = Modifier.padding(vertical = 2.dp))
            }
        }
        if (breakdown.codemodeManagedToolCount > 0) {
            Text(
                text = stringResource(
                    R.string.chat_page_context_breakdown_codemode_summary,
                    breakdown.codemodeManagedToolCount,
                    breakdown.codemodeDeferredMcpCount,
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }

    FilledTonalButton(
        onClick = onOpenCompress,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 38.dp)
            .testTag("context_breakdown_open_compress"),
    ) {
        Text(stringResource(R.string.chat_page_context_breakdown_open_compress))
    }
}
