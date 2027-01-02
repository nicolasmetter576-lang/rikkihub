package me.rerere.rikkihub.ui.components.ai

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.TransactionHistory
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.service.ContextEdit
import me.rerere.rikkihub.service.ContextMeter
import me.rerere.rikkihub.service.ContextPolicy
import me.rerere.rikkihub.service.ContextPreview
import me.rerere.rikkihub.service.ContextSection
import me.rerere.rikkihub.service.ContextSegment
import me.rerere.rikkihub.service.ContextUsageBreakdown
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.Card
import me.rerere.rikkihub.ui.components.ui.Checkbox
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.workspaceErrorResource
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.keySurface
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.LocalAmoledStrong
import me.rerere.rikkihub.ui.theme.amoledOutline
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import me.rerere.rikkihub.utils.formatNumber
import me.rerere.rikkihub.utils.writeClipboardText
import org.koin.compose.koinInject
import java.text.NumberFormat
import java.util.Locale
import kotlin.uuid.Uuid

private const val SEGMENT_CHUNK_SIZE = 8192

private data class BreakdownSegment(
    val color: Color,
    val label: String,
    val tokens: Int,
)

private data class ContextUiError(
    val title: String,
    val detail: String,
)

private class AdjustmentDraftState {
    var baseline by mutableStateOf<ContextPolicy?>(null)
    var edited by mutableStateOf(ContextPolicy())
    var variables by mutableStateOf("{}")
    var hint by mutableStateOf("")
    var also by mutableStateOf(emptySet<String>())
    var toolsExpanded by mutableStateOf(false)
    var toolFilter by mutableStateOf("")
    var historyFilter by mutableStateOf("")
    var openCorrectionIds by mutableStateOf(emptySet<String>())

    fun syncFrom(policy: ContextPolicy) {
        baseline = policy
        edited = policy
        variables = policy.variables.toString()
        hint = policy.compressionHint?.toString().orEmpty()
        also = emptySet()
    }

    fun resetToDefault(temporary: Map<String, me.rerere.rikkihub.service.TemporaryContext>) {
        edited = ContextPolicy(temporary = temporary)
        variables = "{}"
        hint = ""
        also = emptySet()
        openCorrectionIds = emptySet()
    }
}

internal fun resolveContextOriginDestination(origin: String?): Screen? {
    val value = origin?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val area = value.substringBefore('/')
    val id = value.substringAfter('/', missingDelimiterValue = "")
    return when (area) {
        "assistant" -> id.takeIf { it.isNotBlank() }?.let { Screen.AssistantPrompt(it) }
        "memory" -> id.takeIf { it.isNotBlank() }?.let { Screen.AssistantMemory(it) }
        "workspace" -> id.takeIf { it.isNotBlank() }?.let { Screen.WorkspaceDetail(it) }
        "book" -> id.takeIf { it.isNotBlank() }?.let { Screen.Lorebook(it) }
        "character" -> id.takeIf { it.isNotBlank() }?.let { Screen.CharacterDetail(it) }
        "subagent" -> id.takeIf { it.isNotBlank() }?.let { Screen.SettingSubagentPresets(it) }
        "generic_subagent" -> id.takeIf { it.isNotBlank() }?.let { Screen.AssistantGenericSubagent(it) }
        "skills" -> Screen.Skills
        "tools" -> Screen.SettingTools
        "library" -> Screen.Prompts(0)
        "dice" -> Screen.Prompts(2)
        "cli" -> Screen.SettingCli
        else -> null
    }
}

private val SOURCE_GROUP_ORDER = listOf(
    "prompt", "templates", "world_info", "tools", "tool_group",
    "history", "draft", "checkpoint", "dice", "error",
)

private fun ContextSection.sourceGroupKey(): String = when (kind) {
    "prompt", "system" -> "prompt"
    "template", "variables" -> "templates"
    "world_info" -> "world_info"
    "tools", "tool" -> "tools"
    "tool_group" -> "tool_group"
    "history" -> "history"
    "draft" -> "draft"
    "checkpoint" -> "checkpoint"
    "dice" -> "dice"
    "error" -> "error"
    else -> kind
}

private fun buildKeyedSections(sections: List<ContextSection>): List<Pair<String, ContextSection>> {
    val seen = HashMap<String, Int>(sections.size)
    return sections.map { section ->
        val base = buildString {
            append(section.kind).append('|')
            append(section.messageId.orEmpty()).append('|')
            append(section.delivery.orEmpty()).append('|')
            append(section.title).append('|')
            append(section.source).append('|')
            append(section.omitted.orEmpty())
        }
        val count = seen.getOrDefault(base, 0)
        seen[base] = count + 1
        "$base#$count" to section
    }
}

private fun defaultBasePrompt(data: ContextPreview): String {
    for (section in data.sections) {
        if (section.omitted != null) continue
        section.segments.firstOrNull { it.kind == "assistant_prompt" || it.kind == "role_prompt" }
            ?.text?.takeIf { it.isNotBlank() }?.let { return it }
    }
    return data.sections.firstOrNull { it.omitted == null && it.kind == "prompt" }?.text.orEmpty()
}

private fun buildUiError(
    context: android.content.Context,
    titleRes: Int,
    error: Throwable,
    turnBusy: Boolean,
): ContextUiError {
    val msg = error.message?.trim().orEmpty()
    val staleText = context.getString(R.string.context_preview_stale)
    val localized = workspaceErrorResource(msg)
    val detail = when {
        localized != null -> context.getString(localized)
        turnBusy || msg.contains("busy", ignoreCase = true) || msg.contains("pending approval", ignoreCase = true) ->
            context.getString(R.string.ctx_err_busy_detail)
        error is IllegalArgumentException || msg == staleText || msg.contains("stale", ignoreCase = true) ->
            context.getString(R.string.ctx_err_stale_detail)
        msg.isNotEmpty() -> "$msg\n${context.getString(R.string.ctx_err_generic_detail)}"
        else -> context.getString(R.string.ctx_err_generic_detail)
    }
    return ContextUiError(context.getString(titleRes), detail)
}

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
    onDestination: ((Screen) -> Unit)? = null,
    onReconnectHistory: (() -> Unit)? = null,
    historyStatus: String? = null,
    contextDisplayToggle: me.rerere.rikkihub.ui.components.message.tools.ContextDisplayToggle? = null,
) {
    val chat = koinInject<ChatService>()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val colors = MaterialTheme.colorScheme

    var refresh by remember { mutableIntStateOf(0) }
    var mode by remember(role) { mutableIntStateOf(0) }
    var preview by remember(role, refresh) { mutableStateOf<ContextPreview?>(null) }
    var stats by remember(role, refresh) { mutableStateOf<ContextUsageBreakdown?>(null) }
    var fault by remember(role, refresh) { mutableStateOf<ContextUiError?>(null) }
    var faultExpanded by remember(fault) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    var searchOpen by remember(role) { mutableStateOf(false) }
    var search by remember(role) { mutableStateOf("") }
    var expandedKeys by remember(role) { mutableStateOf(emptySet<String>()) }
    var focus by remember(role) { mutableStateOf<String?>(null) }
    var scrollToToolsToken by remember(role) { mutableIntStateOf(0) }
    var pendingLeave by remember { mutableStateOf<(() -> Unit)?>(null) }

    val orderListState = remember(role) { LazyListState() }
    val sourceListState = remember(role) { LazyListState() }
    val omittedListState = remember(role) { LazyListState() }
    val adjustListState = remember(role) { LazyListState() }
    val draft = remember(role) { AdjustmentDraftState() }

    val parsedVars = remember(draft.variables) {
        runCatching { Json.parseToJsonElement(draft.variables) as? JsonObject }.getOrNull()
    }
    val isExpertRole = role.startsWith("expert:")
    val hintTrimmed = draft.hint.trim()
    val parsedHint = if (isExpertRole) draft.edited.compressionHint else hintTrimmed.toIntOrNull()
    val hintValid = isExpertRole || hintTrimmed.isEmpty() || (parsedHint != null && parsedHint > 0)
    val varsValid = parsedVars != null
    val formValid = varsValid && hintValid
    val nextPolicy = draft.edited.copy(
        variables = parsedVars ?: draft.edited.variables,
        compressionHint = parsedHint,
    )
    val currentData = preview
    val baselinePolicy = draft.baseline
    val dirty = baselinePolicy != null && (
        nextPolicy != baselinePolicy || draft.also.isNotEmpty() || !varsValid || !hintValid
    )

    LaunchedEffect(currentData) {
        val data = currentData ?: return@LaunchedEffect
        if (draft.baseline == null || !dirty) {
            draft.syncFrom(data.policy)
        }
        if (mode == 4 && data.sections.none { it.omitted != null }) {
            mode = 0
        }
        if (mode == 3 && (data.cli || isExpertRole)) {
            mode = 0
        }
    }

    LaunchedEffect(role, refresh) {
        try {
            preview = onLoad()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fault = buildUiError(context, R.string.ctx_err_load_title, e, turnBusy)
        }
    }

    LaunchedEffect(mode, role, refresh) {
        if (mode == 3 && stats == null) {
            try {
                stats = onStats()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fault = buildUiError(context, R.string.ctx_err_load_title, e, turnBusy)
            }
        }
    }

    fun requestLeave(action: () -> Unit) {
        if (busy) return
        if (dirty) {
            pendingLeave = action
        } else {
            action()
        }
    }

    fun changeMemory(update: suspend (Uuid) -> Unit) {
        if (busy || turnBusy) {
            toaster.show(context.getString(R.string.freehand_context_busy))
            return
        }
        busy = true
        fault = null
        scope.launch {
            try {
                update(conversationId)
                refresh++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fault = buildUiError(context, R.string.ctx_err_memory_title, e, turnBusy)
            } finally {
                busy = false
            }
        }
    }

    val latestDirty by rememberUpdatedState(dirty)
    val latestBusy by rememberUpdatedState(busy)
    val latestOnDismiss by rememberUpdatedState(onDismiss)
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        confirmValueChange = { target ->
            if (target == SheetValue.Hidden && (latestBusy || latestDirty)) {
                if (!latestBusy && latestDirty) pendingLeave = latestOnDismiss
                false
            } else true
        },
    )

    BackHandler(enabled = dirty || busy) {
        if (!busy && dirty) pendingLeave = onDismiss
    }

    ModalBottomSheet(
        onDismissRequest = { requestLeave(onDismiss) },
        modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)),
        sheetState = sheetState,
        sheetGesturesEnabled = !dirty && !busy,
    ) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.88f)
                    .padding(horizontal = AppSpacing.sm)
                    .imePadding(),
            ) {
                // Header: title + role dropdown + right-pinned [🔍 (only 0/1/4)] [🕒记录] [↻]
                Row(
                    modifier = Modifier.fillMaxWidth().height(38.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        stringResource(R.string.chat_page_context_breakdown_title),
                        style = MaterialTheme.typography.compactSheetTitle,
                        maxLines = 1,
                    )
                    Box(Modifier.weight(1f)) {
                        Box(
                            modifier = Modifier
                                .heightIn(min = 32.dp)
                                .clip(MaterialTheme.shapes.small)
                                .clickable(enabled = !busy, role = Role.Button) { picking = true }
                                .padding(horizontal = 6.dp, vertical = 4.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            Text(
                                text = (roles[role] ?: role) + " ▾",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = colors.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        DropdownMenu(expanded = picking, onDismissRequest = { picking = false }) {
                            roles.forEach { (key, label) ->
                                DropdownMenuItem(
                                    text = { Text(label) },
                                    onClick = {
                                        picking = false
                                        if (key != role) requestLeave { onRole(key) }
                                    },
                                )
                            }
                        }
                    }
                    if (mode in setOf(0, 1, 4)) {
                        IconButton(
                            onClick = {
                                if (searchOpen && search.isBlank()) {
                                    searchOpen = false
                                } else if (searchOpen) {
                                    search = ""
                                    searchOpen = false
                                } else {
                                    searchOpen = true
                                }
                            },
                            enabled = !busy,
                            modifier = Modifier.size(32.dp),
                        ) {
                            Icon(
                                imageVector = HugeIcons.Search01,
                                contentDescription = stringResource(R.string.ctx_filter),
                                modifier = Modifier.size(17.dp),
                                tint = if (searchOpen || search.isNotBlank()) colors.primary else colors.onSurfaceVariant,
                            )
                        }
                    }
                    Row(
                        modifier = Modifier
                            .heightIn(min = 32.dp)
                            .clip(MaterialTheme.shapes.small)
                            .clickable(enabled = !busy, role = Role.Button) { requestLeave(onOpenRecords) }
                            .padding(horizontal = 6.dp, vertical = 4.dp)
                            .testTag("context_reconstruction_records"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.TransactionHistory,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp),
                            tint = colors.onSurfaceVariant,
                        )
                        Text(
                            text = stringResource(R.string.ctx_open_records),
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                    IconButton(
                        onClick = { requestLeave { fault = null; refresh++ } },
                        enabled = !busy,
                        modifier = Modifier.size(32.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Refresh01,
                            contentDescription = stringResource(R.string.cli_agy_refresh),
                            modifier = Modifier.size(17.dp),
                            tint = colors.onSurfaceVariant,
                        )
                    }
                }

                fault?.let { err ->
                    ErrorNoticeBanner(
                        error = err,
                        expanded = faultExpanded,
                        onToggle = { faultExpanded = !faultExpanded },
                    )
                }

                val reconnect: @Composable () -> Unit = {
                    if (onReconnectHistory != null) TextButton(
                        onClick = { requestLeave(onReconnectHistory) },
                        enabled = !busy,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                        modifier = Modifier.heightIn(min = 32.dp).testTag("context_reconnect_history"),
                    ) { Text(stringResource(R.string.workspace_history_reconnect), fontSize = 13.sp) }
                }
                if (onReconnectHistory != null) {
                    val status = when (historyStatus) {
                        "CONNECTED" -> R.string.workspace_history_connected
                        "WAITING_SOURCE" -> R.string.workspace_history_wait
                        "NEEDS_CHOICE" -> R.string.workspace_history_missing
                        "PARTIAL" -> R.string.cli_history_status_partial
                        "NOT_INCLUDED" -> R.string.workspace_history_none
                        "UNKNOWN" -> R.string.workspace_history_unknown
                        else -> null
                    }
                    if (status != null) Text(stringResource(status), style = MaterialTheme.typography.bodySmall)
                }
                val data = preview
                if (data == null) {
                    if (fault != null) reconnect()
                    if (fault == null) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 6.dp))
                    return@Column
                }

                val managed = role == "main" && data.cli && freehandAgy
                val meter = data.meter
                if (!isExpertRole && mode != 2 && mode != 3) {
                    CompactMeterCard(meter = meter, managed = managed)
                }

                val omittedCount = remember(data.sections) { data.sections.count { it.omitted != null } }
                val tabs = buildList {
                    add(0 to R.string.ctx_order)
                    add(1 to R.string.ctx_sources)
                    add(2 to R.string.ctx_edit)
                    if (!data.cli && !isExpertRole) add(3 to R.string.ctx_stats)
                    if (omittedCount > 0) add(4 to R.string.wc_unused)
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(34.dp)
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    tabs.forEach { (index, labelRes) ->
                        val selected = mode == index
                        val label = if (index == 4) {
                            "${stringResource(labelRes)}·$omittedCount"
                        } else {
                            stringResource(labelRes)
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .clip(MaterialTheme.shapes.small)
                                .clickable(enabled = !busy, role = Role.Tab) {
                                    mode = index
                                    fault = null
                                    if (index == 2) focus = null
                                }
                                .padding(horizontal = 8.dp)
                                .testTag("context_inspect_tab_$index"),
                            contentAlignment = Alignment.Center,
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = label,
                                    fontSize = 13.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (selected) colors.primary else colors.onSurfaceVariant,
                                    maxLines = 1,
                                )
                                if (index == 2 && dirty) {
                                    Box(
                                        Modifier
                                            .padding(start = 3.dp)
                                            .size(5.dp)
                                            .clip(CircleShape)
                                            .background(colors.primary),
                                    )
                                }
                            }
                            if (selected) {
                                Box(
                                    Modifier
                                        .align(Alignment.BottomCenter)
                                        .width(24.dp)
                                        .height(2.dp)
                                        .clip(CircleShape)
                                        .background(colors.primary),
                                )
                            }
                        }
                    }
                    reconnect()
                }
                HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.6f))

                when (mode) {
                    2 -> ContextAdjustment(
                        data = data,
                        roles = roles,
                        focus = focus,
                        onClearFocus = { focus = null },
                        busy = busy,
                        draft = draft,
                        parsedVars = parsedVars,
                        hintValid = hintValid,
                        formValid = formValid,
                        nextPolicy = nextPolicy,
                        listState = adjustListState,
                        scrollToToolsToken = scrollToToolsToken,
                        onSave = { edit ->
                            if (busy) return@ContextAdjustment
                            busy = true
                            fault = null
                            scope.launch {
                                try {
                                    onSave(edit)
                                    draft.syncFrom(edit.policy)
                                    refresh++
                                    mode = 0
                                    focus = null
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    fault = buildUiError(context, R.string.ctx_err_save_title, e, turnBusy)
                                } finally {
                                    busy = false
                                }
                            }
                        },
                    )

                    3 -> Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val result = stats
                        if (result != null) {
                            BreakdownContent(
                                breakdown = result,
                                onOpenCompress = onOpenCompress?.let { fn -> { requestLeave(fn) } },
                            )
                        } else if (fault == null) {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                        }
                    }

                    else -> {
                        if (searchOpen || search.isNotBlank()) {
                            OutlinedTextField(
                                value = search,
                                onValueChange = { search = it },
                                placeholder = { Text(stringResource(R.string.ctx_filter), fontSize = 13.sp) },
                                textStyle = MaterialTheme.typography.bodySmall,
                                singleLine = true,
                                trailingIcon = {
                                    IconButton(
                                        onClick = {
                                            search = ""
                                            searchOpen = false
                                        },
                                        modifier = Modifier.size(28.dp),
                                    ) {
                                        Icon(HugeIcons.Cancel01, null, Modifier.size(15.dp))
                                    }
                                },
                                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                            )
                        }

                        val keyedAll = remember(data.sections) { buildKeyedSections(data.sections) }
                        val roleSystem = stringResource(R.string.ctx_role_system)
                        val roleUser = stringResource(R.string.ctx_role_user)
                        val roleAssistant = stringResource(R.string.ctx_role_assistant)
                        val roleTool = stringResource(R.string.ctx_role_tool)
                        fun localizedTitle(raw: String): String = when (raw) {
                            "SYSTEM" -> roleSystem
                            "USER" -> roleUser
                            "ASSISTANT" -> roleAssistant
                            "TOOL" -> roleTool
                            else -> raw
                        }
                        val ordered = remember(keyedAll, mode, search, roleSystem, roleUser, roleAssistant, roleTool) {
                            val filtered = keyedAll.filter { (_, section) ->
                                val visible = when (mode) {
                                    4 -> section.omitted != null
                                    0 -> section.omitted == null && section.kind !in setOf("template", "variables", "world_info", "tool_group")
                                    else -> section.omitted == null
                                }
                                if (!visible) return@filter false
                                if (search.isBlank()) return@filter true
                                section.title.contains(search, true) ||
                                    localizedTitle(section.title).contains(search, true) ||
                                    section.text.contains(search, true) ||
                                    section.source.contains(search, true) ||
                                    section.omitted?.contains(search, true) == true ||
                                    section.segments.any {
                                        it.label.contains(search, true) ||
                                            it.text.contains(search, true) ||
                                            it.source.contains(search, true)
                                    }
                            }
                            if (mode == 1) {
                                filtered.sortedBy { (_, section) ->
                                    val idx = SOURCE_GROUP_ORDER.indexOf(section.sourceGroupKey())
                                    if (idx < 0) Int.MAX_VALUE else idx
                                }
                            } else filtered
                        }

                        val activeListState = when (mode) {
                            1 -> sourceListState
                            4 -> omittedListState
                            else -> orderListState
                        }
                        val activeFreehand = data.freehand?.takeIf {
                            it.active || it.pending || it.canUndo || it.retainedDisplay
                        }

                        key(mode) {
                            LazyColumn(
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                                state = activeListState,
                                contentPadding = PaddingValues(vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                if (mode == 0 && search.isBlank()) {
                                    data.scriptChanges?.let { changes ->
                                        item(key = "tavern_changes") {
                                            var expanded by remember(changes) { mutableStateOf(false) }
                                            TextButton(onClick = { expanded = !expanded }) {
                                                Text(stringResource(R.string.tavern_change_summary, changes.added, changes.removed, changes.edited))
                                            }
                                            if (expanded) {
                                                Column(Modifier.padding(horizontal = 12.dp)) {
                                                    changes.history.forEach { edit ->
                                                        Text(if (edit.after == null) stringResource(R.string.tavern_history_omitted, edit.floor)
                                                            else stringResource(R.string.tavern_history_edit, edit.floor, edit.before, edit.after))
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    if (activeFreehand != null) {
                                        item(key = "freehand_memory") {
                                            FreehandWorkingMemory(
                                                memory = activeFreehand,
                                                busy = busy || turnBusy,
                                                onUndo = { changeMemory { chat.undoFreehandMemory(it) } },
                                                onRestore = { changeMemory { chat.restoreFreehandOriginalMemory(it) } },
                                                contextDisplayToggle = contextDisplayToggle.takeIf { role == "main" },
                                            )
                                        }
                                    }
                                    if (managed) {
                                        item(key = "freehand_agy") {
                                            FreehandAgyContext(
                                                busy = busy || turnBusy,
                                                onCompact = onOpenCompress?.takeIf { canCompact }?.let { fn -> { requestLeave(fn) } },
                                                onSummary = { requestLeave(onAgySummary) },
                                            )
                                        }
                                    }
                                }
                                if (data.rebuild) {
                                    item(key = "cli_rebuild_notice") {
                                        Text(
                                            stringResource(R.string.ctx_rebuild),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = colors.primary,
                                            modifier = Modifier.padding(vertical = 2.dp),
                                        )
                                    }
                                }
                                itemsIndexed(ordered, key = { _, (itemKey, _) -> itemKey }) { index, (itemKey, section) ->
                                    if (mode == 1 && ordered.getOrNull(index - 1)?.second?.sourceGroupKey() != section.sourceGroupKey()) {
                                        Text(
                                            section.groupLabel(),
                                            style = MaterialTheme.typography.labelLarge,
                                            color = colors.primary,
                                            modifier = Modifier.padding(top = if (index == 0) 0.dp else 6.dp, bottom = 3.dp),
                                        )
                                    }
                                    SectionCard(
                                        section = section,
                                        index = index + 1,
                                        open = itemKey in expandedKeys,
                                        onToggle = {
                                            expandedKeys = if (itemKey in expandedKeys) expandedKeys - itemKey else expandedKeys + itemKey
                                        },
                                        onDestination = onDestination?.let { nav -> { dest -> requestLeave { nav(dest) } } },
                                        onSource = { sec -> requestLeave { onSource(sec) } },
                                        onEdit = {
                                            fault = null
                                            if (section.kind == "tools" || section.kind == "tool") {
                                                focus = null
                                                draft.toolsExpanded = true
                                                draft.toolFilter = if (section.title in data.tools) section.title else ""
                                                scrollToToolsToken++
                                                mode = 2
                                            } else {
                                                focus = section.messageId
                                                mode = 2
                                            }
                                        },
                                    )
                                }
                            }
                        }

                        val showCompress = !managed && onOpenCompress != null
                        val showSend = onSend != null && data.token != null
                        if (showSend) {
                            Text(
                                stringResource(R.string.ctx_send_hint),
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant,
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        }
                        if (showCompress || showSend) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (showCompress) {
                                    TextButton(
                                        onClick = { requestLeave(onOpenCompress) },
                                        enabled = !busy,
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                        modifier = Modifier.height(34.dp).testTag("context_breakdown_open_compress"),
                                    ) {
                                        Text(stringResource(R.string.chat_page_compress_context))
                                    }
                                } else {
                                    Spacer(Modifier.width(1.dp))
                                }
                                if (showSend) {
                                    val sendAction = onSend
                                    val sendToken = data.token
                                    FilledTonalButton(
                                        onClick = {
                                            requestLeave {
                                                if (!busy) {
                                                    busy = true
                                                    fault = null
                                                    scope.launch {
                                                        try {
                                                            sendAction.invoke(sendToken)
                                                        } catch (cancel: CancellationException) {
                                                            throw cancel
                                                        } catch (e: Exception) {
                                                            fault = buildUiError(context, R.string.ctx_err_send_title, e, turnBusy)
                                                        } finally {
                                                            busy = false
                                                        }
                                                    }
                                                }
                                            }
                                        },
                                        enabled = !busy,
                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
                                        modifier = Modifier.height(34.dp).testTag("context_send_preview"),
                                    ) {
                                        Text(stringResource(R.string.ctx_send))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    pendingLeave?.let { proceed ->
        AlertDialog(
            onDismissRequest = { pendingLeave = null },
            title = { Text(stringResource(R.string.work_unsaved)) },
            confirmButton = {
                TextButton(onClick = {
                    pendingLeave = null
                    currentData?.let { draft.syncFrom(it.policy) }
                    proceed()
                }) {
                    Text(stringResource(R.string.ctx_discard_confirm), color = colors.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingLeave = null }) {
                    Text(stringResource(R.string.ctx_keep_editing))
                }
            },
        )
    }
}

@Composable
private fun ErrorNoticeBanner(
    error: ContextUiError,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Card(
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        colors = CardDefaults.cardColors(
            containerColor = colors.errorContainer,
            contentColor = colors.onErrorContainer,
        ),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onToggle),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = "${error.title} · ${stringResource(R.string.ctx_err_tap_detail)}",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(if (expanded) "▴" else "▾", style = MaterialTheme.typography.labelMedium)
            }
            if (expanded) {
                SelectionContainer {
                    Text(error.detail, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun CompactMeterCard(
    meter: ContextMeter,
    managed: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val intFormat = remember { NumberFormat.getIntegerInstance() }
    val headline = if (meter.used == null) {
        val pending = stringResource(R.string.ctx_pending)
        if (meter.window != null && meter.window > 0) {
            "$pending / ${intFormat.format(meter.window)} tokens"
        } else pending
    } else {
        buildString {
            if (meter.estimated) append("≈ ")
            append(intFormat.format(meter.used))
            if (meter.window != null && meter.window > 0) {
                append(" / ")
                append(intFormat.format(meter.window))
            }
            append(" tokens")
        }
    }
    val percentText = meter.used?.let { used ->
        meter.window?.takeIf { it > 0 }?.let { win ->
            String.format(Locale.US, "%.1f%%", used * 100f / win)
        }
    }
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp, bottom = 2.dp)
            .testTag("context_inspector_meter"),
        colors = CardDefaults.cardColors(containerColor = colors.surfaceContainerHigh),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = headline,
                    fontSize = 13.5.sp,
                    lineHeight = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (percentText != null) {
                    Text(
                        text = percentText,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = colors.primary,
                        maxLines = 1,
                    )
                }
            }
            ContextScale(meter, height = 6.dp)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (meter.used != null) {
                    Text(
                        text = stringResource(if (meter.estimated) R.string.ctx_meter_estimated else R.string.ctx_meter_measured),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                if (meter.model.isNotBlank()) {
                    Text(
                        text = if (meter.used != null) "· ${meter.model}" else meter.model,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
                Text(
                    text = if (managed) stringResource(R.string.freehand_agy_context) else meter.thresholdText(),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.primary,
                    maxLines = 1,
                )
            }
            if (meter.basis == "model") {
                Text(
                    stringResource(R.string.ctx_estimate),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun localizedRoleTitle(raw: String): String = when (raw) {
    "SYSTEM" -> stringResource(R.string.ctx_role_system)
    "USER" -> stringResource(R.string.ctx_role_user)
    "ASSISTANT" -> stringResource(R.string.ctx_role_assistant)
    "TOOL" -> stringResource(R.string.ctx_role_tool)
    else -> raw
}

@Composable
private fun segmentDisplayLabel(segment: ContextSegment): String {
    val defaultName = when (segment.kind) {
        "assistant_prompt" -> stringResource(R.string.ctx_seg_assistant_prompt)
        "freehand_guide" -> stringResource(R.string.ctx_seg_freehand_guide)
        "workspace_reminder" -> stringResource(R.string.ctx_seg_workspace_reminder)
        "workspace_env" -> stringResource(R.string.ctx_seg_workspace_env)
        "workspace_instructions" -> stringResource(R.string.ctx_seg_workspace_instructions)
        "memory" -> stringResource(R.string.ctx_seg_memory)
        "skills" -> stringResource(R.string.ctx_seg_skills)
        "tool_prompt" -> stringResource(R.string.ctx_seg_tool_prompt)
        "parallel_tools" -> stringResource(R.string.ctx_seg_parallel_tools)
        "world_info" -> stringResource(R.string.ctx_seg_world_info)
        "character" -> stringResource(R.string.ctx_seg_character)
        "message_title" -> stringResource(R.string.ctx_seg_message_title)
        "project_delivery" -> stringResource(R.string.ctx_seg_project_delivery)
        "dice" -> stringResource(R.string.ctx_seg_dice)
        "role_prompt" -> stringResource(R.string.ctx_seg_role_prompt)
        "message" -> stringResource(R.string.ctx_seg_message)
        "document" -> stringResource(R.string.ctx_seg_document)
        "workspace_file_snapshot" -> stringResource(R.string.ctx_seg_workspace_file_snapshot)
        "board" -> stringResource(R.string.ctx_seg_board)
        "correction" -> stringResource(R.string.ctx_seg_correction)
        "time_reminder" -> stringResource(R.string.ctx_seg_time_reminder)
        "history_guide" -> stringResource(R.string.ctx_seg_history_guide)
        else -> segment.label.ifBlank { segment.kind }
    }
    val custom = segment.label.trim()
    return when {
        custom.isEmpty() -> defaultName
        custom.equals(defaultName, ignoreCase = true) -> defaultName
        segment.kind == "workspace_instructions" && custom.equals("AGENTS.md", ignoreCase = true) -> defaultName
        segment.kind == "workspace_instructions" -> custom
        segment.kind == "freehand_guide" && custom.contains("Freehand", ignoreCase = true) -> custom
        else -> "$defaultName · $custom"
    }
}

@Composable
private fun ContextSection.groupLabel() = when (sourceGroupKey()) {
    "history" -> stringResource(R.string.ctx_history)
    "templates" -> stringResource(R.string.ctx_templates)
    "tools" -> stringResource(R.string.ctx_tools)
    "tool_group" -> stringResource(R.string.ctx_tool_group)
    "draft" -> stringResource(R.string.ctx_draft)
    "checkpoint" -> stringResource(R.string.journal_compression)
    "prompt" -> stringResource(R.string.assistant_page_system_prompt)
    "world_info" -> stringResource(R.string.regex_script_placement_world_info)
    "dice" -> stringResource(R.string.dice_result_title)
    "error" -> stringResource(R.string.ctx_unavailable)
    else -> kind
}

@Composable
internal fun omissionLabel(kind: String, omitted: String?): String? = when (omitted) {
    null -> null
    "invalidated" -> stringResource(R.string.ctx_invalidated)
    "reference" -> stringResource(R.string.ctx_reference)
    "disabled" -> stringResource(R.string.ctx_disabled)
    "duplicate" -> stringResource(R.string.ctx_duplicate)
    "retained" -> stringResource(R.string.ctx_retained)
    "unavailable" -> stringResource(R.string.ctx_unavailable)
    "history" -> stringResource(R.string.ctx_omitted)
    "freehand" -> stringResource(R.string.ctx_reason_freehand)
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
    "budget" -> stringResource(if (kind == "world_info") R.string.ctx_reason_budget else R.string.ctx_reason_context_budget)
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
private fun SectionCard(
    section: ContextSection,
    index: Int,
    open: Boolean,
    onToggle: () -> Unit,
    onDestination: ((Screen) -> Unit)?,
    onSource: (ContextSection) -> Unit,
    onEdit: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val copiedMessage = stringResource(R.string.copied)
    val status = omissionLabel(section.kind, section.omitted)
    val delivery = when (section.delivery) {
        "WORKSPACE_AGENT_FILE" -> stringResource(R.string.ctx_delivery_workspace_agent_file)
        "AGENT_MD_BODY" -> stringResource(R.string.ctx_delivery_agent_md_body)
        "SYSTEM_PROMPT_APPEND" -> stringResource(R.string.ctx_delivery_system_prompt_append)
        "SESSION_START" -> stringResource(R.string.ctx_delivery_session_start)
        "USER_PROMPT_BLOCK" -> stringResource(R.string.ctx_delivery_user_prompt_block)
        else -> section.delivery
    }
    val prefix = when (section.kind) {
        "tool_group" -> stringResource(R.string.ctx_tool_group) + " · "
        "template" -> stringResource(R.string.ctx_template) + " · "
        "variables" -> stringResource(R.string.tavern_sheet_variables) + " · "
        "draft" -> stringResource(R.string.ctx_draft) + " · "
        else -> ""
    }
    val displayTitle = localizedRoleTitle(section.title)
    val segmentLabels = if (section.segments.isNotEmpty()) {
        section.segments.map { segmentDisplayLabel(it) }
    } else emptyList()
    val sectionDest = resolveContextOriginDestination(section.origin)

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = colors.surfaceContainer),
    ) {
        Column(Modifier.fillMaxWidth()) {
            // Only the card header toggles collapse so ColorOS text selection in body is never hijacked.
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button, onClick = onToggle)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "$index  $prefix$displayTitle",
                        modifier = Modifier.weight(1f),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (section.tokens != null) {
                        Text(
                            "≈ ${section.tokens.formatNumber()}",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                    Text(if (open) "  ▴" else "  ▾", color = colors.primary)
                }
                if (section.segments.isEmpty() && section.source.isNotBlank() &&
                    section.source != section.title &&
                    section.source !in setOf("SYSTEM", "USER", "ASSISTANT", "TOOL", "RikkiHub")
                ) {
                    Text(
                        section.source,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.primary,
                    )
                }
                if (delivery != null) {
                    Text(delivery, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                }
                if (status != null) {
                    Text(
                        status,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (section.omitted == "reference") colors.error else colors.onSurfaceVariant,
                    )
                }
                if (!open) {
                    val collapsedPath = when {
                        segmentLabels.size >= 2 -> segmentLabels.distinct().joinToString(" · ")
                        segmentLabels.size == 1 -> segmentLabels.single().takeIf { it.isNotBlank() && it != displayTitle }
                        else -> null
                    }
                    if (collapsedPath != null) {
                        Text(
                            text = collapsedPath,
                            fontSize = 11.5.sp,
                            lineHeight = 15.sp,
                            color = colors.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    val previewExcerpt = remember(section.text) {
                        section.text.trim().take(320).replace('\n', ' ')
                    }
                    if (previewExcerpt.isNotEmpty()) {
                        Text(
                            text = previewExcerpt,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
            }

            if (open) {
                if (section.segments.isNotEmpty() || section.text.isNotEmpty()) {
                val readShape = MaterialTheme.shapes.small
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp)
                        .clip(readShape)
                        .background(colors.surfaceContainerLowest)
                        .border(0.65.dp, colors.outlineVariant, readShape)
                        .amoledOutline(readShape)
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                ) {
                    val labelWidth = maxWidth * 0.75f
                    SelectionContainer {
                        Column(Modifier.fillMaxWidth()) {
                            when {
                                section.segments.size >= 2 -> {
                                    section.segments.forEachIndexed { segIdx, seg ->
                                        val segLabel = segmentLabels[segIdx]
                                        val segDest = resolveContextOriginDestination(seg.origin)
                                        DisableSelection {
                                            if (segIdx == 0) {
                                                Row(
                                                    modifier = Modifier.fillMaxWidth().padding(bottom = 3.dp),
                                                    horizontalArrangement = Arrangement.End,
                                                    verticalAlignment = Alignment.CenterVertically,
                                                ) {
                                                    SegmentOriginLabel(segLabel, segDest, labelWidth, onDestination)
                                                }
                                            } else {
                                                Row(
                                                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                ) {
                                                    Canvas(Modifier.weight(1f).height(1.dp)) {
                                                        drawLine(
                                                            colors.outlineVariant,
                                                            Offset(0f, center.y),
                                                            Offset(size.width, center.y),
                                                            strokeWidth = 1.dp.toPx(),
                                                            pathEffect = PathEffect.dashPathEffect(
                                                                floatArrayOf(4.dp.toPx(), 3.dp.toPx()),
                                                            ),
                                                        )
                                                    }
                                                    SegmentOriginLabel(segLabel, segDest, labelWidth, onDestination)
                                                }
                                            }
                                        }
                                        ChunkedSelectableText(seg.text)
                                    }
                                }

                                section.segments.size == 1 -> {
                                    val seg = section.segments.single()
                                    val segLabel = segmentLabels.single()
                                    val segDest = resolveContextOriginDestination(seg.origin)
                                    if (segDest != null || (segLabel.isNotBlank() && segLabel != displayTitle)) {
                                        DisableSelection {
                                            Row(
                                                modifier = Modifier.fillMaxWidth().padding(bottom = 3.dp),
                                                horizontalArrangement = Arrangement.End,
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                SegmentOriginLabel(segLabel, segDest, labelWidth, onDestination)
                                            }
                                        }
                                    }
                                    ChunkedSelectableText(seg.text)
                                }

                                else -> ChunkedSelectableText(section.text)
                            }
                        }
                    }
                }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    TextButton(
                        onClick = {
                            if (context.writeClipboardText(section.text)) {
                                toaster.show(copiedMessage)
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        modifier = Modifier.height(32.dp),
                    ) {
                        Icon(HugeIcons.Copy01, null, Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.ctx_copy_full), style = MaterialTheme.typography.labelMedium)
                    }
                    if ((sectionDest != null && onDestination != null) || section.messageId != null) {
                        TextButton(
                            onClick = {
                                if (sectionDest != null && onDestination != null) onDestination(sectionDest)
                                else onSource(section)
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            modifier = Modifier.height(32.dp),
                        ) {
                            Text(stringResource(R.string.ctx_source), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    if (section.kind != "draft" && section.kind != "error") {
                        TextButton(
                            onClick = onEdit,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            modifier = Modifier.height(32.dp),
                        ) {
                            Text(stringResource(R.string.ctx_edit), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SegmentOriginLabel(
    label: String,
    destination: Screen?,
    maxWidth: Dp,
    onDestination: ((Screen) -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    val clickable = destination != null && onDestination != null
    val color = if (clickable) colors.primary else colors.onSurfaceVariant.copy(alpha = 0.7f)
    Row(
        modifier = Modifier
            .widthIn(max = maxWidth)
            .then(
                if (clickable) {
                    Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .clickable(role = Role.Button) { onDestination(destination) }
                        .padding(horizontal = 3.dp, vertical = 1.dp)
                } else Modifier,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            modifier = Modifier.weight(1f, fill = false),
            color = color,
            fontSize = 11.sp,
            lineHeight = 15.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (clickable) {
            Text(
                text = " ↗",
                color = color,
                fontSize = 11.sp,
                lineHeight = 15.sp,
                maxLines = 1,
            )
        }
    }
}

@Composable
internal fun ChunkedSelectableText(text: String) {
    if (text.length <= SEGMENT_CHUNK_SIZE) {
        Text(text, style = MaterialTheme.typography.bodySmall)
        return
    }
    var page by remember(text) { mutableIntStateOf(0) }
    val pageCount = (text.length + SEGMENT_CHUNK_SIZE - 1) / SEGMENT_CHUNK_SIZE
    val safePage = page.coerceIn(0, pageCount - 1)
    val startRaw = safePage * SEGMENT_CHUNK_SIZE
    val endRaw = minOf(startRaw + SEGMENT_CHUNK_SIZE, text.length)
    fun boundary(i: Int): Int = if (i in 1 until text.length && text[i].isLowSurrogate()) i - 1 else i
    Text(text.substring(boundary(startRaw), boundary(endRaw)), style = MaterialTheme.typography.bodySmall)
    DisableSelection {
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.End,
        ) {
            TextButton(
                onClick = { page = (safePage - 1).coerceAtLeast(0) },
                enabled = safePage > 0,
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                modifier = Modifier.height(26.dp),
            ) { Text("‹", fontSize = 13.sp) }
            Text("${safePage + 1} / $pageCount", style = MaterialTheme.typography.labelSmall)
            TextButton(
                onClick = { page = (safePage + 1).coerceAtMost(pageCount - 1) },
                enabled = safePage < pageCount - 1,
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                modifier = Modifier.height(26.dp),
            ) { Text("›", fontSize = 13.sp) }
        }
    }
}

@Composable
private fun ColumnScope.ContextAdjustment(
    data: ContextPreview,
    roles: Map<String, String>,
    focus: String?,
    onClearFocus: () -> Unit,
    busy: Boolean,
    draft: AdjustmentDraftState,
    parsedVars: JsonObject?,
    hintValid: Boolean,
    formValid: Boolean,
    nextPolicy: ContextPolicy,
    listState: LazyListState,
    scrollToToolsToken: Int,
    onSave: (ContextEdit) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val toaster = LocalToaster.current
    val isExpert = data.role.startsWith("expert:")

    val history = remember(data, focus) {
        val sections = data.sections.filter { it.messageId != null }.distinctBy { it.messageId }
        val groups = sections.filter { it.kind == "tool_group" }.groupBy { it.messageId?.substringBefore("/tool/") }
        val parents = sections.filterNot { it.kind == "tool_group" }
        val activeFirst = parents.filter { it.omitted == null }.asReversed()
        val omittedAfter = parents.filter { it.omitted != null }.asReversed()
        val orderedParents = (activeFirst + omittedAfter).let { list ->
            if (focus == null) list else list.sortedByDescending { parent ->
                parent.messageId == focus || focus.startsWith("${parent.messageId}/tool/")
            }
        }
        orderedParents.flatMap { parent -> listOf(parent) + groups[parent.messageId].orEmpty() }
    }

    val roleSystem = stringResource(R.string.ctx_role_system)
    val roleUser = stringResource(R.string.ctx_role_user)
    val roleAssistant = stringResource(R.string.ctx_role_assistant)
    val roleTool = stringResource(R.string.ctx_role_tool)
    fun roleName(raw: String) = when (raw) {
        "SYSTEM" -> roleSystem
        "USER" -> roleUser
        "ASSISTANT" -> roleAssistant
        "TOOL" -> roleTool
        else -> raw
    }

    val filteredHistory = remember(history, draft.historyFilter, focus, roleSystem, roleUser, roleAssistant, roleTool) {
        val q = draft.historyFilter.trim()
        if (focus != null || q.isEmpty()) history else history.filter { section ->
            section.title.contains(q, true) ||
                roleName(section.title).contains(q, true) ||
                section.source.contains(q, true) ||
                section.text.contains(q, true) ||
                section.segments.any { it.text.contains(q, true) || it.label.contains(q, true) }
        }
    }

    LaunchedEffect(scrollToToolsToken) {
        if (scrollToToolsToken > 0 && focus == null && data.tools.isNotEmpty()) {
            listState.scrollToItem(1)
        }
    }

    val hasChanges = nextPolicy != data.policy || draft.also.isNotEmpty()
    val isDefault = draft.edited == ContextPolicy(temporary = data.policy.temporary) &&
        draft.variables.trim() == "{}" && draft.hint.isBlank() && draft.also.isEmpty()
    val clearsFreehand = data.role == "main" &&
        data.freehand?.let { it.active || it.pending } == true &&
        nextPolicy.copy(compressionHint = data.policy.compressionHint) != data.policy.copy(compressionHint = data.policy.compressionHint)

    val busyDetail = stringResource(R.string.ctx_err_busy_detail)
    val alreadyDefaultMsg = stringResource(R.string.ctx_already_default)
    val noUnsavedMsg = stringResource(R.string.ctx_no_unsaved_changes)
    val invalidVarsMsg = stringResource(R.string.ctx_err_invalid_vars)
    val invalidHintMsg = stringResource(R.string.ctx_err_invalid_hint)

    LazyColumn(
        modifier = Modifier.weight(1f).fillMaxWidth(),
        state = listState,
        contentPadding = PaddingValues(vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        item(key = "adjust_header") {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.ctx_policy), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                if (focus != null) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = colors.surfaceContainerHigh),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                stringResource(R.string.ctx_focus_banner),
                                style = MaterialTheme.typography.labelMedium,
                                color = colors.primary,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = onClearFocus,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                modifier = Modifier.height(30.dp),
                            ) {
                                Text(stringResource(R.string.ctx_show_all_adjustments), style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                } else {
                    CheckLine(stringResource(R.string.ctx_prompt), draft.edited.prompt != null) { on ->
                        draft.edited = draft.edited.copy(prompt = if (on) defaultBasePrompt(data) else null)
                    }
                    draft.edited.prompt?.let { prompt ->
                        OutlinedTextField(
                            value = prompt,
                            onValueChange = { draft.edited = draft.edited.copy(prompt = it) },
                            label = { Text(stringResource(R.string.assistant_page_system_prompt)) },
                            maxLines = 7,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    OutlinedTextField(
                        value = draft.variables,
                        onValueChange = { draft.variables = it },
                        isError = parsedVars == null,
                        label = { Text(stringResource(R.string.ctx_vars)) },
                        maxLines = 5,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (parsedVars == null) {
                        Text(invalidVarsMsg, style = MaterialTheme.typography.labelSmall, color = colors.error)
                    }
                    if (!isExpert) {
                        OutlinedTextField(
                            value = draft.hint,
                            onValueChange = { draft.hint = it },
                            singleLine = true,
                            isError = !hintValid,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            label = { Text(stringResource(R.string.ctx_hint), fontSize = 12.sp) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (!hintValid) {
                            Text(invalidHintMsg, style = MaterialTheme.typography.labelSmall, color = colors.error)
                        }
                    }
                }
            }
        }

        if (focus == null && data.tools.isNotEmpty()) {
            val enabledCount = data.tools.count { it !in draft.edited.disabledTools }
            item(key = "tools_header") {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = colors.surfaceContainerLow),
                ) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 32.dp)
                                .clickable(role = Role.Button) { draft.toolsExpanded = !draft.toolsExpanded },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                stringResource(R.string.ctx_tools_summary, enabledCount, data.tools.size),
                                style = MaterialTheme.typography.labelLarge,
                                modifier = Modifier.weight(1f),
                            )
                            Text(if (draft.toolsExpanded) "▴" else "▾", color = colors.primary)
                        }
                        if (draft.toolsExpanded) {
                            Text(
                                stringResource(R.string.ctx_tools_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                            )
                            OutlinedTextField(
                                value = draft.toolFilter,
                                onValueChange = { draft.toolFilter = it },
                                singleLine = true,
                                placeholder = { Text(stringResource(R.string.ctx_filter), fontSize = 13.sp) },
                                textStyle = MaterialTheme.typography.bodySmall,
                                trailingIcon = if (draft.toolFilter.isNotEmpty()) {
                                    {
                                        IconButton(onClick = { draft.toolFilter = "" }, modifier = Modifier.size(28.dp)) {
                                            Icon(HugeIcons.Cancel01, null, Modifier.size(14.dp))
                                        }
                                    }
                                } else null,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
            if (draft.toolsExpanded) {
                items(data.tools.filter { it.contains(draft.toolFilter, true) }, key = { "tool_$it" }) { tool ->
                    CheckLine(tool, tool !in draft.edited.disabledTools) { on ->
                        draft.edited = draft.edited.copy(
                            disabledTools = if (on) draft.edited.disabledTools - tool else draft.edited.disabledTools + tool,
                        )
                    }
                }
            }
        }

        if (history.isNotEmpty()) {
            item(key = "history_header") {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.ctx_history), style = MaterialTheme.typography.labelLarge)
                    if (focus == null) {
                        OutlinedTextField(
                            value = draft.historyFilter,
                            onValueChange = { draft.historyFilter = it },
                            singleLine = true,
                            placeholder = { Text(stringResource(R.string.ctx_filter), fontSize = 13.sp) },
                            textStyle = MaterialTheme.typography.bodySmall,
                            trailingIcon = if (draft.historyFilter.isNotEmpty()) {
                                {
                                    IconButton(onClick = { draft.historyFilter = "" }, modifier = Modifier.size(28.dp)) {
                                        Icon(HugeIcons.Cancel01, null, Modifier.size(14.dp))
                                    }
                                }
                            } else null,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
            items(filteredHistory, key = { "hist_${checkNotNull(it.messageId)}" }) { section ->
                val id = checkNotNull(section.messageId)
                val off = id in draft.edited.excluded
                val group = section.kind == "tool_group"
                val parentOff = group && id.substringBefore("/tool/") in draft.edited.excluded
                var shown by remember(id, focus) { mutableStateOf(id == focus) }
                val hasCorrection = id in draft.edited.corrections || id in draft.openCorrectionIds
                val displayRole = roleName(section.title)

                Card(
                    modifier = if (group) Modifier.fillMaxWidth().padding(start = 12.dp) else Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = colors.surfaceContainer),
                ) {
                    Column(Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (group) {
                            Text(
                                stringResource(R.string.ctx_tool_group) + " · " + section.source,
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.primary,
                            )
                        }
                        Text(
                            text = "$displayRole · ${section.text.trim().take(if (shown) 480 else 140).replace('\n', ' ')}",
                            modifier = Modifier.fillMaxWidth().clickable { shown = !shown },
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = if (shown) 6 else 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val excludeLabel = if (parentOff) R.string.ctx_reason_excluded
                        else if (group) R.string.ctx_exclude_tool_group
                        else R.string.ctx_exclude
                        CheckLine(stringResource(excludeLabel), off || parentOff, enabled = !parentOff) { checked ->
                            draft.edited = draft.edited.copy(
                                excluded = if (checked) draft.edited.excluded + id else draft.edited.excluded - id,
                            )
                        }
                        if (!group && !off) {
                            if (hasCorrection) {
                                OutlinedTextField(
                                    value = draft.edited.corrections[id].orEmpty(),
                                    onValueChange = { text ->
                                        draft.edited = draft.edited.copy(
                                            corrections = if (text.isEmpty()) draft.edited.corrections - id
                                            else draft.edited.corrections + (id to text),
                                        )
                                    },
                                    label = { Text(stringResource(R.string.ctx_correction)) },
                                    maxLines = 4,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                TextButton(
                                    onClick = {
                                        draft.edited = draft.edited.copy(corrections = draft.edited.corrections - id)
                                        draft.openCorrectionIds = draft.openCorrectionIds - id
                                    },
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                    modifier = Modifier.height(28.dp),
                                ) {
                                    Text(stringResource(R.string.ctx_correction_remove), style = MaterialTheme.typography.labelMedium)
                                }
                            } else {
                                TextButton(
                                    onClick = { draft.openCorrectionIds = draft.openCorrectionIds + id },
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                    modifier = Modifier.height(28.dp),
                                ) {
                                    Text(stringResource(R.string.ctx_correction), style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                    }
                }
            }
        }

        if (roles.size > 1) {
            item(key = "link_header") {
                Text(stringResource(R.string.ctx_link), style = MaterialTheme.typography.labelLarge)
            }
            items(roles.keys.filterNot { it == data.role }, key = { "link_$it" }) { other ->
                CheckLine(roles.getValue(other), other in draft.also) { on ->
                    draft.also = if (on) draft.also + other else draft.also - other
                }
            }
        }
    }

    if (clearsFreehand) {
        Text(
            stringResource(R.string.ctx_edit_clears_freehand),
            style = MaterialTheme.typography.labelSmall,
            color = colors.error,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
    if (data.policy.temporary.isNotEmpty()) {
        Text(
            stringResource(R.string.ctx_reset_keeps_rules),
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
    if (nextPolicy != data.policy) {
        Text(
            stringResource(R.string.work_rebuild),
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant,
            modifier = Modifier.padding(top = 2.dp),
        )
    }

    val resetAvailable = !busy && !isDefault
    val applyAvailable = !busy && formValid && hasChanges
    val applyShape = MaterialTheme.shapes.small
    val applyBg = if (LocalAmoledStrong.current) Color.Transparent else colors.secondaryContainer
    val applyFg = if (LocalAmoledStrong.current) colors.onSurface else colors.onSecondaryContainer

    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .heightIn(min = 34.dp)
                .clip(applyShape)
                .clickable(role = Role.Button) {
                    if (resetAvailable) {
                        draft.resetToDefault(data.policy.temporary)
                    } else {
                        toaster.show(if (busy) busyDetail else alreadyDefaultMsg)
                    }
                }
                .then(if (!resetAvailable) Modifier.semantics { disabled() }.alpha(0.38f) else Modifier)
                .padding(horizontal = 8.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                stringResource(R.string.ctx_reset),
                style = MaterialTheme.typography.labelLarge,
                color = colors.primary,
            )
        }
        Box(
            modifier = Modifier
                .heightIn(min = 34.dp)
                .clip(applyShape)
                .keySurface(applyBg, applyShape, pressed = false)
                .amoledOutline(applyShape)
                .clickable(role = Role.Button) {
                    if (applyAvailable) {
                        onSave(ContextEdit(data.role, nextPolicy, data.policy, draft.also))
                    } else {
                        val reason = when {
                            busy -> busyDetail
                            parsedVars == null -> invalidVarsMsg
                            !hintValid -> invalidHintMsg
                            else -> noUnsavedMsg
                        }
                        toaster.show(reason)
                    }
                }
                .then(if (!applyAvailable) Modifier.semantics { disabled() }.alpha(0.38f) else Modifier)
                .padding(horizontal = 14.dp, vertical = 6.dp)
                .testTag("context_apply"),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                stringResource(R.string.ctx_apply),
                style = MaterialTheme.typography.labelLarge,
                color = applyFg,
            )
        }
    }
}

@Composable
private fun CheckLine(label: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 34.dp)
            .clickable(enabled = enabled) { onChange(!checked) }
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled, modifier = Modifier.size(24.dp))
    }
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
internal fun ContextScale(meter: ContextMeter, height: Dp = 8.dp) {
    val window = meter.window?.takeIf { it > 0 } ?: return
    val accent = MaterialTheme.colorScheme.primary
    val base = MaterialTheme.colorScheme.outlineVariant
    val mark = MaterialTheme.colorScheme.tertiary
    Canvas(Modifier.fillMaxWidth().height(height)) {
        val mid = size.height / 2
        val used = (meter.used ?: 0).toFloat() / window
        drawLine(base, Offset(0f, mid), Offset(size.width, mid), 3.dp.toPx(), cap = StrokeCap.Round)
        if (used > 0f) {
            drawLine(
                accent,
                Offset(0f, mid),
                Offset(size.width * used.coerceAtMost(1f), mid),
                3.dp.toPx(),
                cap = StrokeCap.Round,
            )
        }
        meter.threshold?.takeIf { it in 1..window }?.let {
            val x = size.width * it / window
            drawLine(mark, Offset(x, 0f), Offset(x, size.height), 2.dp.toPx(), cap = StrokeCap.Round)
        }
    }
}

@Composable
private fun BreakdownContent(
    breakdown: ContextUsageBreakdown,
    onOpenCompress: (() -> Unit)?,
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

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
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

    if (onOpenCompress != null) {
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
}
