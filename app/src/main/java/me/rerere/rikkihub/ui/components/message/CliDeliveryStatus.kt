package me.rerere.rikkihub.ui.components.message

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.board.WorkTask
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.service.agyBodyParts
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.service.ExtractedDeliveryClip
import me.rerere.rikkihub.service.TurnWorkDelivery
import me.rerere.rikkihub.service.WorkCoordinator
import me.rerere.rikkihub.service.WorkDeliveryProjection
import me.rerere.rikkihub.service.WorkSupplementDestination
import me.rerere.rikkihub.ui.components.ui.rememberLongLineText
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.hooks.LocalInsertionDraft
import me.rerere.rikkihub.web.routes.resolveDeliveryClip
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.ui.theme.LocalReadingColors
import me.rerere.rikkihub.utils.writeClipboardText
import okio.utf8Size
import org.koin.compose.koinInject
import java.text.NumberFormat
import kotlin.uuid.Uuid

private val NON_DISPLAY_CLI_HISTORY = setOf("action", "stale", "unsent", "manual", "cancelled")

internal enum class CliDeliveryState {
    FULL, PARTIAL, MISSING, REFERENCE, UNKNOWN,
}

internal fun UIMessage.CliInput.deliveryState(): CliDeliveryState {
    val safeTotal = totalBytes.coerceAtLeast(0L)
    val safeRetained = retainedBytes?.takeIf { it >= 0L && kind != "reference" }
    return when {
        kind == "reference" -> CliDeliveryState.REFERENCE
        safeRetained == null -> CliDeliveryState.UNKNOWN
        safeTotal == 0L -> CliDeliveryState.FULL
        safeRetained == 0L -> CliDeliveryState.MISSING
        safeRetained < safeTotal -> CliDeliveryState.PARTIAL
        else -> CliDeliveryState.FULL
    }
}

private fun String.toCliDeliveryState(): CliDeliveryState = when (this) {
    "full" -> CliDeliveryState.FULL
    "partial" -> CliDeliveryState.PARTIAL
    "missing" -> CliDeliveryState.MISSING
    "reference" -> CliDeliveryState.REFERENCE
    else -> CliDeliveryState.UNKNOWN
}

internal fun hasCliDeliveryStatus(message: UIMessage): Boolean {
    if (message.role != MessageRole.ASSISTANT && message.role != MessageRole.USER) return false
    if (message.stopped != null || message.cliNotices.any { it.kind in noticeLabels }) return true
    if (message.role == MessageRole.USER && message.cliInput.isEmpty()) return false
    val status = message.cliHistoryStatus
    if (status != null && status !in NON_DISPLAY_CLI_HISTORY) return true
    return message.cliInput.any {
        val state = it.deliveryState()
        state == CliDeliveryState.PARTIAL || state == CliDeliveryState.MISSING
    }
}

private fun isCurrentQuestionItem(item: UIMessage.CliInput): Boolean =
    item.kind == "text" && item.messageId != null && (item.role == null || item.role == "user") &&
        (item.scope == null || item.scope == "current")

/**
 * Finds the immediately preceding user message for this assistant turn without ever crossing
 * an earlier assistant reply (so work deliveries or multi-reply turns never steal an earlier question).
 */
internal fun findAdjacentUserMessage(turnNodes: List<MessageNode>, assistantMessageId: Uuid): UIMessage? {
    val index = turnNodes.indexOfFirst { node ->
        node.currentMessage.id == assistantMessageId || node.messages.any { it.id == assistantMessageId }
    }
    if (index <= 0) return null
    for (i in (index - 1) downTo 0) {
        val msg = turnNodes[i].currentMessage
        if (msg.isContextCheckpoint) continue
        return if (msg.role == MessageRole.USER) msg else null
    }
    return null
}

private fun findMessageById(turnNodes: List<MessageNode>, id: Uuid?): UIMessage? {
    if (id == null) return null
    for (node in turnNodes) {
        if (node.currentMessage.id == id) return node.currentMessage
        node.messages.firstOrNull { it.id == id }?.let { return it }
    }
    return null
}

private fun UIMessage.rawBodyText(): String =
    parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }

// ---- U1: LocalTurnSource & DeliveryKey projection (isolates expanded CLI cards from unrelated tail streaming) ----

internal data class DeliveryDocRef(
    val partIndex: Int,
    val url: String,
    val fileName: String,
    val mime: String,
)

internal data class DeliveryToolRef(
    val partIndex: Int,
    val toolCallId: String,
    val toolName: String,
    val outputText: String,
)

internal data class DeliveryNodeRef(
    val nodeId: Uuid,
    val selectedId: Uuid,
    val candidateCount: Int,
    val matchingCandidateCount: Int,
    val isSelected: Boolean,
    val stoppedBodySlots: List<Int>?,
    val textParts: List<Pair<Int, String>>,
    val documentRefs: List<DeliveryDocRef>,
    val toolRefs: List<DeliveryToolRef>,
)

internal data class DeliveryKey(
    val conversationId: Uuid?,
    val generation: Long,
    val anchor: Uuid,
    val selectedAnchor: Uuid?,
    val inputs: List<UIMessage.CliInput>,
    val primaryUserId: Uuid?,
    val primaryUserText: String?,
    val sources: List<DeliveryNodeRef>,
    val sourceKind: String,
)

internal data class DeliverySourceSnapshot(
    val nodes: List<MessageNode>,
    val key: DeliveryKey,
    val primaryUserMessage: UIMessage?,
)

internal interface TurnSource {
    val conversationId: Uuid?
    val generation: Long
    fun current(): List<MessageNode>
    fun delivery(anchor: Uuid, inputs: List<UIMessage.CliInput>): Flow<DeliverySourceSnapshot>
}

internal val LocalTurnSource = compositionLocalOf<TurnSource?> { null }

internal class MutableTurnSource(
    conversationId: Uuid?,
    generation: Long = 0L,
    initialNodes: List<MessageNode> = emptyList(),
    private val sourceKind: String = "main",
) : TurnSource {
    private data class SnapshotState(
        val conversationId: Uuid?,
        val generation: Long,
        val nodes: List<MessageNode>,
    )

    private val _state = MutableStateFlow(SnapshotState(conversationId, generation, initialNodes))

    override val conversationId: Uuid?
        get() = _state.value.conversationId

    override val generation: Long
        get() = _state.value.generation

    override fun current(): List<MessageNode> = _state.value.nodes

    fun update(nodes: List<MessageNode>) {
        val prev = _state.value
        if (prev.nodes !== nodes) {
            _state.value = prev.copy(nodes = nodes)
        }
    }

    fun update(conversationId: Uuid?, generation: Long, nodes: List<MessageNode>) {
        val prev = _state.value
        if (prev.conversationId != conversationId || prev.generation != generation || prev.nodes !== nodes) {
            _state.value = SnapshotState(conversationId, generation, nodes)
        }
    }

    override fun delivery(anchor: Uuid, inputs: List<UIMessage.CliInput>): Flow<DeliverySourceSnapshot> =
        _state
            .map { state -> projectDeliverySource(state.nodes, state.conversationId, state.generation, anchor, inputs, sourceKind) }
            .distinctUntilChangedBy { it.key }
}

private fun summarizeMessageForDelivery(
    node: MessageNode,
    refId: Uuid,
): DeliveryNodeRef {
    val matching = node.messages.filter { it.id == refId }
    val primary = if (node.currentMessage.id == refId) node.currentMessage else matching.first()
    val textParts = ArrayList<Pair<Int, String>>()
    val docRefs = ArrayList<DeliveryDocRef>()
    val toolRefs = ArrayList<DeliveryToolRef>()
    primary.parts.forEachIndexed { idx, part ->
        when (part) {
            is UIMessagePart.Text -> textParts.add(idx to part.text)
            is UIMessagePart.Document -> docRefs.add(DeliveryDocRef(idx, part.url, part.fileName, part.mime))
            is UIMessagePart.Tool -> {
                val out = part.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
                toolRefs.add(DeliveryToolRef(idx, part.toolCallId, part.toolName, out))
            }
            else -> Unit
        }
    }
    return DeliveryNodeRef(
        nodeId = node.id,
        selectedId = node.currentMessage.id,
        candidateCount = node.messages.size,
        matchingCandidateCount = matching.size,
        isSelected = node.currentMessage.id == refId,
        stoppedBodySlots = primary.stopped?.bodySlots?.toList(),
        textParts = textParts,
        documentRefs = docRefs,
        toolRefs = toolRefs,
    )
}

internal fun projectDeliverySource(
    nodes: List<MessageNode>,
    conversationId: Uuid?,
    generation: Long,
    anchor: Uuid,
    inputs: List<UIMessage.CliInput>,
    sourceKind: String = "main",
): DeliverySourceSnapshot {
    val anchorNode = nodes.firstOrNull { node ->
        node.currentMessage.id == anchor || node.messages.any { it.id == anchor }
    }
    val selectedAnchor = anchorNode?.currentMessage?.id
    val anchorMessage = anchorNode?.let { node ->
        if (node.currentMessage.id == anchor) node.currentMessage
        else node.messages.firstOrNull { it.id == anchor }
    }

    val explicitId = inputs.firstOrNull {
        (it.kind == "text" || it.kind == "document") &&
            (it.scope == null || it.scope == "current") &&
            it.messageId != null &&
            (it.role == null || it.role == "user")
    }?.messageId
    val primaryUserMessage = when {
        explicitId != null -> findMessageById(nodes, explicitId)?.takeIf { it.role == MessageRole.USER }
        anchorMessage?.role == MessageRole.USER -> anchorMessage
        inputs.isEmpty() -> findAdjacentUserMessage(nodes, anchor)
        else -> null
    }

    // Collect ONLY referenced message IDs (anchor, primary user, explicit CliInput messageIds);
    // unrelated tail messages are excluded so streaming tail text never changes DeliveryKey.
    val referencedIds = LinkedHashSet<Uuid>()
    referencedIds.add(anchor)
    primaryUserMessage?.id?.let(referencedIds::add)
    for (input in inputs) {
        input.messageId?.let(referencedIds::add)
    }

    val sources = ArrayList<DeliveryNodeRef>()
    for (refId in referencedIds) {
        for (node in nodes) {
            if (node.currentMessage.id == refId || node.messages.any { it.id == refId }) {
                sources.add(summarizeMessageForDelivery(node, refId))
            }
        }
    }

    val key = DeliveryKey(
        conversationId = conversationId,
        generation = generation,
        anchor = anchor,
        selectedAnchor = selectedAnchor,
        inputs = inputs,
        primaryUserId = primaryUserMessage?.id,
        primaryUserText = primaryUserMessage?.rawBodyText(),
        sources = sources,
        sourceKind = sourceKind,
    )
    return DeliverySourceSnapshot(
        nodes = nodes,
        key = key,
        primaryUserMessage = primaryUserMessage,
    )
}

private data class ResolvedDeliveryItem(
    val key: String,
    val kind: String,
    val labelDetail: String?,
    val callContinuation: Boolean,
    val state: CliDeliveryState,
    val retainedBytes: Long?,
    val totalBytes: Long,
    val isGap: Boolean,
    val isWork: Boolean,
    val clip: ExtractedDeliveryClip?,
    val unlocatableSource: Boolean,
    val canInsert: Boolean,
    val inputIndex: Int? = null,
    val arrivedLater: Boolean = false,
    val stoppedSource: UIMessage? = null,
)

private data class ResolvedDeliveryBundle(
    val items: List<ResolvedDeliveryItem>,
    val workDelivery: TurnWorkDelivery?,
    val legacyClip: ExtractedDeliveryClip?,
)

private val noticeLabels = mapOf(
    "no_answer_request" to R.string.cli_delivery_no_request,
    "budget_error" to R.string.cli_delivery_budget_error,
    "current_summary" to R.string.cli_delivery_current_summary,
    "history_summary" to R.string.cli_delivery_history_summary,
    "compacted" to R.string.cli_history_status_compressed,
)

@StringRes
private fun primaryStatusHeadline(message: UIMessage): Int? {
    val status = message.cliHistoryStatus
    if (status == "uncertain") {
        val hasTools = message.getTools().isNotEmpty()
        return if (hasTools && message.stopped != null) R.string.cli_delivery_tool_interrupted else R.string.cli_history_status_uncertain
    }
    val notices = message.cliNotices.map { it.kind }
    if ("no_answer_request" in notices) return R.string.cli_delivery_no_request
    if ("budget_error" in notices) return R.string.cli_delivery_budget_error
    val inputs = message.cliInput
    val question = inputs.filter { isCurrentQuestionItem(it) && it.call != "continuation" }
    if (question.isNotEmpty() && question.all { it.deliveryState() == CliDeliveryState.MISSING } &&
        "current_summary" !in notices
    ) return R.string.cli_delivery_question_missing
    if (question.any { it.partial } && question.any { (it.retainedBytes ?: 0L) > 0 }) return R.string.cli_delivery_text_partial
    val materialGap = inputs.any {
        !isCurrentQuestionItem(it) && it.deliveryState() in setOf(CliDeliveryState.PARTIAL, CliDeliveryState.MISSING)
    }
    if (materialGap) return R.string.cli_delivery_material_partial
    if (inputs.any { it.partial && it.call == "continuation" }) return R.string.cli_history_status_input_partial
    if (message.stopped != null) return R.string.cli_delivery_stopped
    if ("current_summary" in notices) return R.string.cli_delivery_current_summary
    if ("history_summary" in notices) return R.string.cli_delivery_history_summary
    if (question.any { it.partial }) return R.string.cli_history_status_input_partial
    if ("compacted" in notices && status == null) return R.string.cli_history_status_compressed
    return when (status) {
        "input_partial" -> R.string.cli_history_status_input_partial
        "compressed" -> R.string.cli_history_status_compressed
        "restored" -> R.string.cli_history_status_restored
        "partial" -> R.string.cli_history_status_partial
        "disabled" -> R.string.cli_history_status_disabled
        "lost" -> R.string.cli_history_status_lost
        "lost_partial" -> R.string.cli_history_status_lost_partial
        "lost_restored" -> R.string.cli_history_status_lost_restored
        null -> null
        else -> if (status in NON_DISPLAY_CLI_HISTORY) null else R.string.cli_delivery_status_generic
    }
}

@StringRes
private fun kindLabelRes(kind: String): Int = when (kind) {
    "text" -> R.string.cli_delivery_kind_text
    "document" -> R.string.cli_delivery_kind_document
    "history" -> R.string.cli_delivery_kind_history
    "work" -> R.string.cli_delivery_kind_work
    "tool" -> R.string.cli_delivery_kind_tool
    "reference" -> R.string.cli_delivery_kind_reference
    "request" -> R.string.cli_delivery_kind_request
    else -> R.string.cli_delivery_kind_other
}

@StringRes
private fun stateLabelRes(state: CliDeliveryState): Int = when (state) {
    CliDeliveryState.FULL -> R.string.cli_delivery_state_full
    CliDeliveryState.PARTIAL -> R.string.cli_delivery_state_partial
    CliDeliveryState.MISSING -> R.string.cli_delivery_state_missing
    CliDeliveryState.REFERENCE -> R.string.cli_delivery_state_reference
    CliDeliveryState.UNKNOWN -> R.string.cli_delivery_state_unknown
}

private fun formatByteCount(bytes: Long): String = "${NumberFormat.getIntegerInstance().format(bytes)} B"

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CliDeliveryStatusSection(
    message: UIMessage,
    turnNodes: List<MessageNode>,
    conversationId: Uuid?,
    onInsertDraft: ((String) -> Boolean)?,
    onEditUserMessage: ((UIMessage) -> Unit)?,
    onOpenContextBreakdown: (() -> Unit)?,
    onQuote: ((String, UIMessage?) -> Boolean)? = null,
    onOpenWorkTask: ((WorkTask) -> Unit)? = null,
    onReconnectHistory: (() -> Unit)? = null,
    workspaceConnected: Boolean = false,
) {
    val headlineRes = remember(message, workspaceConnected) {
        primaryStatusHeadline(message) ?: R.string.workspace_history_connected.takeIf { workspaceConnected }
    } ?: return
    val statusTag = message.cliHistoryStatus ?: when {
        workspaceConnected -> "workspace_connected"
        message.stopped != null -> "stopped"
        message.cliNotices.isNotEmpty() -> message.cliNotices.first().kind
        else -> "input_partial"
    }
    val uncertain = message.cliHistoryStatus == "uncertain"
    val colorScheme = MaterialTheme.colorScheme
    val readingInk = LocalReadingColors.current?.ink
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val uiScope = rememberCoroutineScope()
    val service = if (conversationId != null) koinInject<ChatService>() else null
    val work = service?.work
    val files = if (conversationId != null) koinInject<FilesManager>() else null
    val repository = if (conversationId != null) koinInject<ConversationRepository>() else null

    val turnSource = LocalTurnSource.current

    var expanded by rememberSaveable(message.id.toString()) { mutableStateOf(false) }
    var expandGeneration by remember(message.id) { mutableIntStateOf(0) }
    var showOriginal by rememberSaveable(message.id.toString()) { mutableStateOf(false) }
    var openItemKey by remember(message.id) { mutableStateOf<String?>(null) }
    var hasJournalRecords by remember(conversationId, message.id) { mutableStateOf(false) }
    var activeDeliveryKey by remember(message.id, conversationId, turnSource) { mutableStateOf<DeliveryKey?>(null) }
    var primaryUserMessage by remember(message.id, conversationId, turnSource) { mutableStateOf<UIMessage?>(null) }
    var bundle by remember(message.id, message.cliInput, conversationId, turnSource) {
        mutableStateOf<ResolvedDeliveryBundle?>(null)
    }

    val inputs = message.cliInput
    val rawGapItems = remember(inputs) {
        inputs.filter {
            val state = it.deliveryState()
            state == CliDeliveryState.PARTIAL || state == CliDeliveryState.MISSING
        }
    }
    val hasPartialOrMissing = rawGapItems.isNotEmpty() || message.cliHistoryStatus in setOf(
        "input_partial", "partial", "lost", "lost_partial", "disabled",
    )

    // Lazily verify whether ContextJournal has actual records for this turn — never jump to a blank log.
    LaunchedEffect(expanded, conversationId, message.id) {
        if (!expanded || conversationId == null || onOpenContextBreakdown == null) return@LaunchedEffect
        hasJournalRecords = runCatching {
            ContextJournal.hasRelated(conversationId, message.id)
        }.getOrDefault(false)
    }

    // Resolve original/missing text on demand only when expanded, keyed by DeliveryKey so unrelated tail text never re-runs IO.
    if (turnSource != null) {
        LaunchedEffect(expanded, expandGeneration, turnSource, message.id, inputs, conversationId) {
            if (!expanded) return@LaunchedEffect
            val targetGen = expandGeneration
            turnSource.delivery(message.id, inputs).collect { snapshot ->
                val expectedKey = snapshot.key
                if (activeDeliveryKey != expectedKey) {
                    activeDeliveryKey = expectedKey
                    primaryUserMessage = snapshot.primaryUserMessage
                }
                val resolved = withContext(Dispatchers.IO) {
                    resolveDeliveryBundle(
                        anchor = message.id,
                        files = files,
                        inputs = inputs,
                        turnNodes = snapshot.nodes,
                        primaryUserMessage = snapshot.primaryUserMessage,
                        conversationId = conversationId,
                        work = work,
                        repository = repository,
                    )
                }
                if (expanded && expandGeneration == targetGen && activeDeliveryKey == expectedKey) {
                    bundle = resolved
                }
            }
        }
    } else {
        val directSnapshot = if (expanded) {
            remember(message.id, inputs, turnNodes, conversationId) {
                projectDeliverySource(turnNodes, conversationId, 0L, message.id, inputs, "direct")
            }
        } else null
        LaunchedEffect(expanded, expandGeneration, directSnapshot?.key) {
            val snapshot = directSnapshot ?: return@LaunchedEffect
            if (!expanded) return@LaunchedEffect
            val targetGen = expandGeneration
            activeDeliveryKey = snapshot.key
            primaryUserMessage = snapshot.primaryUserMessage
            val resolved = withContext(Dispatchers.IO) {
                resolveDeliveryBundle(
                    anchor = message.id,
                    files = files,
                    inputs = inputs,
                    turnNodes = snapshot.nodes,
                    primaryUserMessage = snapshot.primaryUserMessage,
                    conversationId = conversationId,
                    work = work,
                    repository = repository,
                )
            }
            if (expanded && expandGeneration == targetGen && activeDeliveryKey == snapshot.key) {
                bundle = resolved
            }
        }
    }

    val resolvedItems = bundle?.items
    val workDelivery = bundle?.workDelivery
    val resolvedGapItems = remember(resolvedItems) {
        resolvedItems.orEmpty().filter { it.isGap }
    }
    val effectiveHasGaps = if (resolvedItems == null) rawGapItems.isNotEmpty() else resolvedGapItems.isNotEmpty()
    val isWarning = uncertain || effectiveHasGaps || message.cliHistoryStatus == "input_partial"
    val headlineColor = when {
        uncertain -> colorScheme.error
        isWarning -> colorScheme.error.copy(alpha = 0.9f)
        else -> readingInk?.copy(alpha = 0.78f) ?: colorScheme.onSurfaceVariant
    }
    val expandedStateText = stringResource(
        if (expanded) R.string.cli_delivery_expanded else R.string.cli_delivery_collapsed,
    )

    val draft = LocalInsertionDraft.current
    fun insertVerified(text: String, sources: List<ResolvedDeliveryItem>) {
        if (text.isEmpty() || onInsertDraft == null) return
        val before = draft?.draftValue()
        uiScope.launch {
            try {
                val nodes = conversationId?.let { service?.getConversationIfLoaded(it)?.messageNodes }
                    ?: turnSource?.current()
                    ?: turnNodes
                for (source in sources) {
                    val index = source.inputIndex ?: continue
                    if (resolveDeliveryClip(nodes, message.id, index, files, inputs[index]) != source.clip) {
                        bundle = null
                        toaster.show(context.getString(R.string.cli_delivery_changed), type = ToastType.Warning)
                        return@launch
                    }
                }
                if (sources.any { it.isWork }) {
                    val cid = conversationId?.toString() ?: return@launch
                    if (work == null || workDelivery == null) return@launch
                    val fresh = withContext(Dispatchers.IO) {
                        WorkDeliveryProjection.projectTurnWorkDelivery(work, cid, inputs.filter { it.attempt == workDelivery.request }) { targetCid ->
                            repository?.getActiveConversationSummaries(listOf(targetCid))?.get(targetCid)?.title
                        }
                    }
                    val dest = fresh?.takeIf {
                        it.task.id == workDelivery.task.id && it.attempt == workDelivery.attempt &&
                            it.request == workDelivery.request && it.items == workDelivery.items
                    }?.destination
                    if (dest !is WorkSupplementDestination.MainChatDraft || dest.conversationId != cid) {
                        val reason = when (dest) {
                            WorkSupplementDestination.BlockedRedirected -> R.string.work_supplement_redirected
                            WorkSupplementDestination.BlockedRevoked -> R.string.work_supplement_revoked
                            WorkSupplementDestination.BlockedTargetMissing -> R.string.work_supplement_target_missing
                            WorkSupplementDestination.BlockedUnconfirmed -> R.string.work_supplement_unconfirmed
                            else -> R.string.work_supplement_unavailable
                        }
                        toaster.show(context.getString(reason), type = ToastType.Warning)
                        return@launch
                    }
                }
                val latest = conversationId?.let { service?.getConversationIfLoaded(it) }
                val current = latest?.getMessageNodeByMessageId(message.id)?.currentMessage
                if (draft?.draftValue() != before || service != null && (current?.id != message.id || current.cliInput != inputs)) {
                    toaster.show(context.getString(R.string.cli_delivery_changed), type = ToastType.Warning)
                } else onInsertDraft(text)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                toaster.show(context.getString(R.string.cli_delivery_changed), type = ToastType.Warning)
            }
        }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("cli_history_$statusTag")
                .semantics { stateDescription = expandedStateText }
                .clip(RoundedCornerShape(6.dp))
                .clickable(role = Role.Button) {
                    val next = !expanded
                    expanded = next
                    if (next) expandGeneration++
                }
                .padding(vertical = 4.dp, horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = stringResource(headlineRes),
                modifier = Modifier.weight(1f),
                color = headlineColor,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontWeight = if (isWarning) FontWeight.SemiBold else FontWeight.Medium,
                ),
            )
            GlyphIcon(
                Glyphs.Forward,
                contentDescription = null,
                size = 14.dp,
                tint = headlineColor,
                modifier = Modifier.rotate(if (expanded) 90f else 0f),
            )
        }

        if (expanded) {
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("cli_delivery_panel_${message.id}")
                        .padding(top = 2.dp, bottom = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    HorizontalDivider(color = colorScheme.outlineVariant.copy(alpha = 0.65f))

                    if (workspaceConnected) {
                        Text(
                            text = stringResource(R.string.workspace_history_connected_detail),
                            style = MaterialTheme.typography.bodySmall,
                            color = readingInk?.copy(alpha = 0.72f) ?: colorScheme.onSurfaceVariant,
                        )
                    }

                    // Secondary notes when multiple facts occurred on the same turn
                    if (uncertain && effectiveHasGaps) {
                        Text(
                            text = stringResource(R.string.cli_delivery_material_partial),
                            style = MaterialTheme.typography.bodySmall,
                            color = colorScheme.error.copy(alpha = 0.85f),
                        )
                    }
                    val facts = buildSet {
                        if (message.stopped != null) add(R.string.cli_delivery_stopped)
                        if (message.cliHistoryStatus == "partial" || resolvedGapItems.any { it.stoppedSource != null }) {
                            add(R.string.cli_history_status_partial)
                        }
                        if (message.cliHistoryStatus == "compressed") add(R.string.cli_history_status_compressed)
                        message.cliNotices.mapNotNullTo(this) { noticeLabels[it.kind] }
                        if (R.string.cli_delivery_current_summary in this || R.string.cli_delivery_history_summary in this) {
                            remove(R.string.cli_history_status_compressed)
                        }
                        remove(headlineRes)
                    }
                    facts.forEach { label ->
                        Text(
                            text = stringResource(label),
                            style = MaterialTheme.typography.bodySmall,
                            color = readingInk?.copy(alpha = 0.72f) ?: colorScheme.onSurfaceVariant,
                        )
                    }
                    if (uncertain) {
                        Text(
                            text = stringResource(R.string.cli_delivery_uncertain_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = readingInk?.copy(alpha = 0.75f) ?: colorScheme.onSurfaceVariant,
                        )
                    }

                    val repeatedCalls = inputs.any { it.call == "continuation" }
                    val displayRows = resolvedItems ?: inputs.mapIndexed { idx, item ->
                        val state = if (item.kind == "history" && item.scope == "history" && item.role == "assistant" &&
                            item.messageId != null && item.field == null && item.path.isEmpty()
                        ) {
                            CliDeliveryState.UNKNOWN
                        } else item.deliveryState()
                        ResolvedDeliveryItem(
                            key = "raw:$idx:${item.kind}:${item.messageId}:${item.part}",
                            kind = item.kind,
                            labelDetail = null,
                            callContinuation = item.call == "continuation",
                            state = state,
                            retainedBytes = item.retainedBytes,
                            totalBytes = item.totalBytes,
                            isGap = state == CliDeliveryState.PARTIAL || state == CliDeliveryState.MISSING,
                            isWork = item.kind == "work",
                            clip = null,
                            unlocatableSource = false,
                            canInsert = false,
                        )
                    }
                    val showPerItemActions = resolvedGapItems.size > 1 ||
                        resolvedGapItems.any { it.unlocatableSource || (it.clip != null && !it.clip.exactMissing) }

                    if (displayRows.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            displayRows.forEachIndexed { index, item ->
                                val label = buildString {
                                    val input = item.inputIndex?.let(inputs::get)
                                    val kind = when {
                                        input?.scope == "current" && item.kind == "text" -> R.string.cli_delivery_current
                                        input?.scope == "material" && item.kind == "text" -> R.string.cli_delivery_material
                                        else -> kindLabelRes(item.kind)
                                    }
                                    append(stringResource(kind))
                                    if (!item.labelDetail.isNullOrBlank()) append(" · ").append(item.labelDetail)
                                    if (item.callContinuation) append(" · ").append(stringResource(R.string.cli_delivery_call_continuation))
                                    else if (repeatedCalls) append(" · ").append(stringResource(R.string.cli_delivery_first_call))
                                    if (item.arrivedLater) append(" · ").append(stringResource(R.string.cli_delivery_later_full))
                                }
                                val detail = when (item.state) {
                                    CliDeliveryState.PARTIAL -> {
                                        val retained = item.retainedBytes
                                        if (retained != null && item.totalBytes > 0L) {
                                            stringResource(
                                                R.string.cli_delivery_bytes_ratio,
                                                formatByteCount(retained),
                                                formatByteCount(item.totalBytes),
                                            )
                                        } else stringResource(stateLabelRes(item.state))
                                    }
                                    else -> stringResource(stateLabelRes(item.state))
                                }
                                val statusColor = when (item.state) {
                                    CliDeliveryState.FULL -> colorScheme.primary
                                    CliDeliveryState.PARTIAL, CliDeliveryState.MISSING -> colorScheme.error
                                    CliDeliveryState.REFERENCE, CliDeliveryState.UNKNOWN ->
                                        readingInk?.copy(alpha = 0.72f) ?: colorScheme.onSurfaceVariant
                                }
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 1.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Text(
                                            text = "${index + 1}  $label",
                                            modifier = Modifier.weight(1f),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = readingInk ?: colorScheme.onSurface,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = detail,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = statusColor,
                                        )
                                    }
                                    if (showPerItemActions && item.isGap && item.clip != null && item.clip.text.isNotEmpty()) {
                                        val isItemOpen = openItemKey == item.key
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                                            verticalArrangement = Arrangement.spacedBy(2.dp),
                                        ) {
                                            TextButton(
                                                onClick = { openItemKey = if (isItemOpen) null else item.key },
                                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                                modifier = Modifier
                                                    .heightIn(min = 30.dp)
                                                    .testTag("cli_delivery_item_view_$index"),
                                            ) {
                                                Text(
                                                    text = stringResource(
                                                        when {
                                                            isItemOpen -> R.string.cli_delivery_hide_original
                                                            item.clip.exactMissing && item.state == CliDeliveryState.PARTIAL ->
                                                                R.string.cli_delivery_view_missing
                                                            else -> R.string.cli_delivery_view_original
                                                        },
                                                    ),
                                                    style = MaterialTheme.typography.labelSmall,
                                                )
                                            }
                                            if (item.stoppedSource != null && onQuote != null) {
                                                TextButton(
                                                    onClick = { onQuote(item.clip.text, item.stoppedSource) },
                                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                                    modifier = Modifier.heightIn(min = 30.dp),
                                                ) {
                                                    Text(stringResource(R.string.message_quote), style = MaterialTheme.typography.labelSmall)
                                                }
                                            }
                                            if (item.canInsert && onInsertDraft != null) {
                                                TextButton(
                                                    onClick = { insertVerified(item.clip.text, listOf(item)) },
                                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                                    modifier = Modifier
                                                        .heightIn(min = 30.dp)
                                                        .testTag("cli_delivery_item_insert_$index"),
                                                ) {
                                                    Text(
                                                        text = stringResource(R.string.cli_delivery_insert_draft),
                                                        style = MaterialTheme.typography.labelSmall,
                                                    )
                                                }
                                            }
                                            if (isItemOpen) {
                                                TextButton(
                                                    onClick = {
                                                        context.writeClipboardText(item.clip.text)
                                                        toaster.show(context.getString(R.string.copied), type = ToastType.Success)
                                                    },
                                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                                    modifier = Modifier.heightIn(min = 30.dp),
                                                ) {
                                                    Text(
                                                        text = stringResource(R.string.copy),
                                                        style = MaterialTheme.typography.labelSmall,
                                                    )
                                                }
                                            }
                                        }
                                        if (isItemOpen) {
                                            SelectionContainer {
                                                Text(
                                                    text = rememberLongLineText(item.clip.text),
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .clip(RoundedCornerShape(7.dp))
                                                        .background(colorScheme.surfaceContainerHighest.copy(alpha = 0.55f))
                                                        .heightIn(max = 140.dp)
                                                        .verticalScroll(rememberScrollState())
                                                        .padding(horizontal = 10.dp, vertical = 8.dp)
                                                        .testTag("cli_delivery_item_clip_$index"),
                                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                                    color = readingInk ?: colorScheme.onSurface,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } else if (!uncertain && message.cliNotices.isEmpty() && message.stopped == null) {
                        // Legacy message without structured cliInput evidence
                        Text(
                            text = stringResource(R.string.cli_delivery_legacy_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = readingInk?.copy(alpha = 0.72f) ?: colorScheme.onSurfaceVariant,
                        )
                    }

                    // Bottom combined actions
                    val resolvableGaps = resolvedGapItems.filter { it.clip != null && it.clip.text.isNotEmpty() }
                    val insertableGaps = resolvableGaps.filter { it.canInsert }
                    val combinedClip = when {
                        resolvableGaps.isNotEmpty() -> ExtractedDeliveryClip(
                            text = resolvableGaps.joinToString("\n\n") { it.clip!!.text },
                            exactMissing = resolvableGaps.all { it.clip!!.exactMissing },
                        )
                        inputs.isEmpty() && hasPartialOrMissing -> bundle?.legacyClip
                        else -> null
                    }
                    val insertText = when {
                        insertableGaps.isNotEmpty() -> insertableGaps.joinToString("\n\n") { it.clip!!.text }
                        inputs.isEmpty() && bundle?.legacyClip != null && hasPartialOrMissing -> bundle?.legacyClip?.text
                        else -> null
                    }
                    val hasClipText = combinedClip != null && combinedClip.text.isNotEmpty()
                    val canInsert = !insertText.isNullOrEmpty() && onInsertDraft != null &&
                        (!uncertain || insertableGaps.isNotEmpty())

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (hasClipText) {
                            OutlinedButton(
                                onClick = { showOriginal = !showOriginal },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier
                                    .heightIn(min = 34.dp)
                                    .testTag("cli_delivery_toggle_original"),
                            ) {
                                Text(
                                    text = stringResource(
                                        when {
                                            showOriginal -> R.string.cli_delivery_hide_original
                                            combinedClip.exactMissing -> R.string.cli_delivery_view_missing
                                            else -> R.string.cli_delivery_view_original
                                        },
                                    ),
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                        if (canInsert && insertText != null) {
                            OutlinedButton(
                                onClick = { insertVerified(insertText, insertableGaps) },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier
                                    .heightIn(min = 34.dp)
                                    .testTag("cli_delivery_insert_draft"),
                            ) {
                                Text(
                                    text = stringResource(R.string.cli_delivery_insert_draft),
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                        if (hasClipText && showOriginal) {
                            TextButton(
                                onClick = {
                                    context.writeClipboardText(combinedClip.text)
                                    toaster.show(context.getString(R.string.copied), type = ToastType.Success)
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                modifier = Modifier.heightIn(min = 34.dp),
                            ) {
                                Text(stringResource(R.string.copy), style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        if (workDelivery != null && onOpenWorkTask != null) {
                            TextButton(
                                onClick = { onOpenWorkTask(workDelivery.task) },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                modifier = Modifier
                                    .heightIn(min = 34.dp)
                                    .testTag("cli_delivery_open_work"),
                            ) {
                                Text(
                                    stringResource(R.string.work_details),
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                        if (message.stopped?.bodySlots?.isNotEmpty() == true && onQuote != null) {
                            TextButton(
                                onClick = { onQuote(message.agyBodyParts().joinToString(""), message) },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                modifier = Modifier.heightIn(min = 34.dp),
                            ) { Text(stringResource(R.string.message_quote), style = MaterialTheme.typography.labelMedium) }
                        }
                        val editUserTarget = primaryUserMessage
                        if (editUserTarget != null && onEditUserMessage != null) {
                            TextButton(
                                onClick = { onEditUserMessage(editUserTarget) },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                modifier = Modifier.heightIn(min = 34.dp),
                            ) {
                                Text(
                                    stringResource(R.string.cli_delivery_edit_original),
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                        if (onReconnectHistory != null && message.cliHistoryStatus in setOf(
                                "disabled", "partial", "lost", "lost_partial",
                            )
                        ) {
                            TextButton(
                                onClick = onReconnectHistory,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                modifier = Modifier.heightIn(min = 34.dp),
                            ) { Text(stringResource(R.string.workspace_history_reconnect)) }
                        }
                        if (hasJournalRecords && onOpenContextBreakdown != null) {
                            TextButton(
                                onClick = onOpenContextBreakdown,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                modifier = Modifier
                                    .heightIn(min = 34.dp)
                                    .testTag("cli_delivery_open_records"),
                            ) {
                                Text(
                                    stringResource(R.string.message_context_records),
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }

                    if (showOriginal && hasClipText) {
                        SelectionContainer {
                            Text(
                                text = rememberLongLineText(combinedClip.text),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(7.dp))
                                    .background(colorScheme.surfaceContainerHighest.copy(alpha = 0.55f))
                                    .heightIn(max = 160.dp)
                                    .verticalScroll(rememberScrollState())
                                    .padding(horizontal = 10.dp, vertical = 8.dp)
                                    .testTag("cli_delivery_clip"),
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                color = readingInk ?: colorScheme.onSurface,
                            )
                        }
                    }

                    // Contextual verification / destination hints
                    val hasUnpinnedGap = resolvableGaps.any { !it.clip!!.exactMissing }
                    val hasUnlocatableGap = resolvedGapItems.any { it.unlocatableSource }
                    if (hasUnpinnedGap) {
                        Text(
                            text = stringResource(R.string.cli_delivery_unpinned_hint),
                            style = MaterialTheme.typography.labelSmall,
                            color = readingInk?.copy(alpha = 0.72f) ?: colorScheme.onSurfaceVariant,
                        )
                    }
                    if (hasUnlocatableGap) {
                        Text(
                            text = stringResource(R.string.cli_delivery_source_missing_hint),
                            style = MaterialTheme.typography.labelSmall,
                            color = readingInk?.copy(alpha = 0.72f) ?: colorScheme.onSurfaceVariant,
                        )
                    }

                    val workGaps = resolvedGapItems.filter { it.isWork }
                    if (workDelivery != null && workGaps.isNotEmpty()) {
                        val dest = workDelivery.destination
                        when (dest) {
                            is WorkSupplementDestination.TaskDraft -> Text(
                                text = stringResource(R.string.work_supplement_task_hint),
                                style = MaterialTheme.typography.labelSmall,
                                color = readingInk?.copy(alpha = 0.72f) ?: colorScheme.onSurfaceVariant,
                            )
                            is WorkSupplementDestination.MainChatDraft -> {
                                if (dest.conversationId == conversationId?.toString()) {
                                    val chatTitle = dest.conversationTitle.ifBlank {
                                        stringResource(R.string.favorite_page_untitled_conversation)
                                    }
                                    Text(
                                        text = stringResource(R.string.work_supplement_main_hint, chatTitle),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = readingInk?.copy(alpha = 0.68f) ?: colorScheme.onSurfaceVariant,
                                    )
                                } else {
                                    Text(
                                        text = stringResource(R.string.work_supplement_target_missing),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colorScheme.error.copy(alpha = 0.85f),
                                    )
                                }
                            }
                            WorkSupplementDestination.BlockedRedirected -> Text(
                                text = stringResource(R.string.work_supplement_redirected),
                                style = MaterialTheme.typography.labelSmall,
                                color = colorScheme.error.copy(alpha = 0.85f),
                            )
                            WorkSupplementDestination.BlockedRevoked -> Text(
                                text = stringResource(R.string.work_supplement_revoked),
                                style = MaterialTheme.typography.labelSmall,
                                color = colorScheme.error.copy(alpha = 0.85f),
                            )
                            WorkSupplementDestination.BlockedTargetMissing -> Text(
                                text = stringResource(R.string.work_supplement_target_missing),
                                style = MaterialTheme.typography.labelSmall,
                                color = colorScheme.error.copy(alpha = 0.85f),
                            )
                            WorkSupplementDestination.BlockedUnconfirmed -> Text(
                                text = stringResource(R.string.work_supplement_unconfirmed),
                                style = MaterialTheme.typography.labelSmall,
                                color = colorScheme.error.copy(alpha = 0.85f),
                            )
                        }
                    } else if (canInsert) {
                        Text(
                            text = stringResource(R.string.cli_delivery_insert_hint),
                            style = MaterialTheme.typography.labelSmall,
                            color = readingInk?.copy(alpha = 0.68f) ?: colorScheme.onSurfaceVariant,
                        )
                    }
                    HorizontalDivider(color = colorScheme.outlineVariant.copy(alpha = 0.65f))
                }
            }
        }
    }
}

private suspend fun resolveDeliveryBundle(
    anchor: Uuid,
    files: FilesManager?,
    inputs: List<UIMessage.CliInput>,
    turnNodes: List<MessageNode>,
    primaryUserMessage: UIMessage?,
    conversationId: Uuid?,
    work: WorkCoordinator?,
    repository: ConversationRepository?,
): ResolvedDeliveryBundle {
    // Same source slot across tool continuations. Identical text in another slot is independent.
    val mostReceived = inputs.indices.filter { index ->
        val item = inputs[index]
        item.messageId != null && item.part != null && item.sha256.isNotBlank()
    }.groupBy { index ->
        inputs[index].let { it.copy(attempt = "", step = null, call = "", path = it.path.drop(1), retainedBytes = null) }
    }.values.flatMap { indices ->
        val best = indices.maxBy { inputs[it].retainedBytes ?: -1L }
        indices.map { it to best }
    }.toMap()

    val shownReplies = mutableSetOf<Uuid>()
    suspend fun buildMessageItem(index: Int, item: UIMessage.CliInput): ResolvedDeliveryItem? {
        // The receipt of a clipped head or tail only covers that piece, not the original body slot.
        val sourceId = item.messageId
        if (item.kind == "history" && item.scope == "history" && item.role == "assistant" &&
            sourceId != null && item.field == null && item.path.isEmpty()
        ) {
            val source = turnNodes.singleOrNull { it.currentMessage.id == sourceId }?.currentMessage
            val slot = item.part
            val stopped = source?.takeIf { slot != null && it.stopped?.bodySlots?.contains(slot) == true }
            val part = slot?.let { stopped?.parts?.getOrNull(it) as? UIMessagePart.Text }
            if (source == null || source.stopped != null && (part == null || part.text.utf8Size() != item.totalBytes)) {
                if (!shownReplies.add(sourceId)) return null
                val original = stopped?.agyBodyParts()?.joinToString("")?.takeIf { it.isNotEmpty() }
                return ResolvedDeliveryItem(
                    key = "stopped:${item.messageId}", kind = item.kind, labelDetail = null,
                    callContinuation = item.call == "continuation", state = CliDeliveryState.UNKNOWN,
                    retainedBytes = null, totalBytes = item.totalBytes, isGap = true, isWork = false,
                    clip = original?.let { ExtractedDeliveryClip(it, exactMissing = false) },
                    unlocatableSource = original == null, canInsert = false, inputIndex = index,
                    stoppedSource = stopped,
                )
            }
        }
        val state = item.deliveryState()
        val best = mostReceived[index] ?: index
        val isGap = index == best && (state == CliDeliveryState.PARTIAL || state == CliDeliveryState.MISSING)
        val document = if (item.kind == "document" || item.kind == "reference") {
            item.part?.let { findMessageById(turnNodes, item.messageId)?.parts?.getOrNull(it) } as? UIMessagePart.Document
        } else null
        val clip = if (isGap) {
            try {
                resolveDeliveryClip(turnNodes, anchor, index, files, item)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }
        } else null
        return ResolvedDeliveryItem(
            key = "msg:$index:${item.kind}:${item.messageId}:${item.part}",
            kind = item.kind,
            inputIndex = index,
            arrivedLater = best > index && item.partial && inputs[best].deliveryState() == CliDeliveryState.FULL,
            labelDetail = document?.fileName?.takeIf { !isGap || clip != null },
            callContinuation = item.call == "continuation",
            state = state,
            retainedBytes = item.retainedBytes,
            totalBytes = item.totalBytes,
            isGap = isGap,
            isWork = false,
            clip = clip,
            unlocatableSource = isGap && (clip == null || clip.text.isEmpty()),
            canInsert = isGap && clip?.exactMissing == true && clip.text.isNotEmpty(),
        )
    }

    val cidStr = conversationId?.toString()
    fun UIMessage.CliInput.belongsToWork(): Boolean =
        kind == "work" || kind == "reference" && messageId == null && role == null

    val workInputs = inputs.filter { it.belongsToWork() }
    val workDelivery = if (work != null && cidStr != null && workInputs.any { it.attempt.isNotBlank() }) {
        runCatching {
            WorkDeliveryProjection.projectTurnWorkDelivery(work, cidStr, workInputs) { targetCid ->
                repository?.getActiveConversationSummaries(listOf(targetCid))?.get(targetCid)?.title
            }
        }.getOrNull()?.takeIf { it.items.isNotEmpty() }
    } else null

    val items = buildList {
        // One request may contain several new envelopes, including nested tool results.
        inputs.forEachIndexed { idx, item ->
            val projected = workDelivery != null && item.attempt == workDelivery.request && item.belongsToWork()
            if (!projected) buildMessageItem(idx, item)?.let { add(it) }
        }
        if (workDelivery != null && work != null) {
            val canInsertWorkIntoMain = workDelivery.destination is WorkSupplementDestination.MainChatDraft &&
                workDelivery.destination.conversationId == cidStr
            for (wItem in workDelivery.items) {
                val state = wItem.delivered.toCliDeliveryState()
                val isGap = wItem.needsSupplement
                val clip = if (isGap) {
                    val raw = runCatching { work.ledger.text(wItem.versionId) }.getOrNull().orEmpty()
                    WorkDeliveryProjection.extractMissingClip(wItem, raw)
                } else null
                add(
                    ResolvedDeliveryItem(
                        key = "work:${wItem.key}",
                        kind = "work",
                        labelDetail = wItem.label.takeIf { it.isNotBlank() && it != "INSTRUCTION" },
                        callContinuation = false,
                        state = state,
                        retainedBytes = wItem.retainedBytes,
                        totalBytes = wItem.totalBytes,
                        isGap = isGap,
                        isWork = true,
                        clip = clip,
                        unlocatableSource = isGap && (clip == null || clip.text.isEmpty()),
                        canInsert = isGap && canInsertWorkIntoMain && clip != null && clip.text.isNotEmpty(),
                    ),
                )
            }
        }
    }

    val legacyClip = if (inputs.isEmpty()) {
        primaryUserMessage?.rawBodyText()?.takeIf { it.isNotEmpty() }
            ?.let { ExtractedDeliveryClip(it, exactMissing = false) }
    } else null

    return ResolvedDeliveryBundle(
        items = items,
        workDelivery = workDelivery,
        legacyClip = legacyClip,
    )
}
