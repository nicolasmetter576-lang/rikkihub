package me.rerere.rikkihub.ui.pages.distill

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.BookOpen01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.FloppyDisk
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillStyleSummary
import me.rerere.rikkihub.data.distill.DistillTrialService
import me.rerere.rikkihub.data.distill.DistillTrialTask
import me.rerere.rikkihub.data.distill.ForgeChoice
import me.rerere.rikkihub.data.distill.ForgeCommand
import me.rerere.rikkihub.data.distill.ForgeDraft
import me.rerere.rikkihub.data.distill.ForgePiece
import me.rerere.rikkihub.data.distill.ForgeSource
import me.rerere.rikkihub.data.distill.ForgeSpan
import me.rerere.rikkihub.data.distill.ForgeStep
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

// ---- Heart (心炼) ----

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ForgeHeartWork(
    draft: ForgeDraft,
    onChange: (ForgeDraft) -> Unit,
    steps: List<ForgeStep>,
    busy: Boolean,
    onCommand: (String, ForgeCommand) -> Unit,
    onTrial: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val exploreSteps = remember(steps) {
        steps.filter { it.kind == "explore" && it.output != null }
    }
    var selectedRoundId by remember(exploreSteps.lastOrNull()?.id) {
        mutableStateOf(exploreSteps.lastOrNull()?.id)
    }
    val activeRound = exploreSteps.firstOrNull { it.id == selectedRoundId } ?: exploreSteps.lastOrNull()
    val roundIndexById = remember(exploreSteps) {
        exploreSteps.mapIndexed { idx, s -> s.id to (idx + 1) }.toMap()
    }
    val pieceIndex = remember(exploreSteps) {
        buildMap<Pair<String, String>, ForgePiece> {
            exploreSteps.forEach { step ->
                step.output?.pieces.orEmpty().forEach { piece ->
                    put(step.id to piece.id, piece)
                }
            }
        }
    }
    val likedChoices = remember(draft.choices) {
        draft.choices.filter { it.choice == "like" }
    }
    val hasIntent = draft.intent.isNotBlank()

    // 1. Intent input
    ForgeSectionCard {
        Text(
            text = stringResource(R.string.forge_work_heart_intent_label),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
        )
        OutlinedTextField(
            value = draft.intent,
            onValueChange = { onChange(draft.copy(intent = it)) },
            placeholder = { Text(stringResource(R.string.forge_work_heart_intent_hint)) },
            minLines = 2,
            maxLines = 6,
            modifier = Modifier.fillMaxWidth(),
        )
        if (!hasIntent) {
            Text(
                text = stringResource(R.string.forge_work_heart_blank_intent),
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
            )
        }
    }

    // 2. Exploration rounds & cross-round selection
    if (exploreSteps.isNotEmpty() && activeRound != null) {
        ForgeSectionCard {
            ForgeStepSelectorBar(
                steps = exploreSteps,
                selectedStepId = activeRound.id,
                onSelect = { selectedRoundId = it },
                labelRes = R.string.forge_work_round_label,
            )
            ForgeStepMetaNotices(step = activeRound)

            // Cross-round liked summary strip (always visible across rounds)
            if (likedChoices.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = stringResource(R.string.forge_work_heart_cross_round, likedChoices.size),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.primary,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        likedChoices.forEach { choice ->
                            val rNum = choice.stepId?.let { roundIndexById[it] }
                            val piece = choice.stepId?.let { pieceIndex[it to choice.id] }
                            val label = buildString {
                                if (rNum != null) append("R$rNum · ")
                                append(piece?.trait?.ifBlank { piece.text.take(18) } ?: choice.id.take(12))
                            }
                            Surface(
                                shape = MaterialTheme.shapes.extraSmall,
                                color = colors.primaryContainer.copy(alpha = 0.7f),
                            ) {
                                Row(
                                    modifier = Modifier.padding(start = 7.dp, end = 4.dp, top = 3.dp, bottom = 3.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        text = label,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.onPrimaryContainer,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Icon(
                                        imageVector = HugeIcons.Cancel01,
                                        contentDescription = stringResource(R.string.forge_work_remove),
                                        tint = colors.onPrimaryContainer,
                                        modifier = Modifier
                                            .size(13.dp)
                                            .clickable {
                                                onChange(
                                                    draft.copy(
                                                        choices = draft.choices.filterNot {
                                                            it.stepId == choice.stepId && it.id == choice.id
                                                        },
                                                    ),
                                                )
                                            },
                                    )
                                }
                            }
                        }
                    }
                }
                HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.45f))
            }

            // Pieces in active round
            val pieces = activeRound.output?.pieces.orEmpty()
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                pieces.forEach { piece ->
                    val existing = draft.choices.firstOrNull {
                        it.stepId == activeRound.id && it.id == piece.id
                    }
                    ForgeHeartPieceCard(
                        roundId = activeRound.id,
                        piece = piece,
                        choice = existing,
                        onUpdateChoice = { nextChoice ->
                            val others = draft.choices.filterNot {
                                it.stepId == activeRound.id && it.id == piece.id
                            }
                            val updated = if (nextChoice == null) others else others + nextChoice.copy(stepId = activeRound.id)
                            onChange(draft.copy(choices = updated))
                        },
                    )
                }
            }

            // Next round direction & overall feedback
            HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.45f))
            OutlinedTextField(
                value = draft.direction,
                onValueChange = { onChange(draft.copy(direction = it)) },
                placeholder = { Text(stringResource(R.string.forge_work_heart_direction_hint)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = draft.feedback,
                onValueChange = { onChange(draft.copy(feedback = it)) },
                placeholder = { Text(stringResource(R.string.forge_work_heart_feedback_hint)) },
                minLines = 1,
                maxLines = 3,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    // 3. Optional target template
    ForgeTemplatePickerRow(
        selectedTemplateId = draft.templateId,
        onSelect = { onChange(draft.copy(templateId = it)) },
    )

    // 4. Primary actions (explore / compose + preview)
    val composeLabel = if (likedChoices.isNotEmpty()) {
        stringResource(R.string.forge_work_heart_compose_count, likedChoices.size)
    } else {
        stringResource(R.string.forge_work_heart_compose)
    }
    val exploreLabel = if (exploreSteps.isEmpty()) {
        stringResource(R.string.forge_work_heart_explore)
    } else {
        stringResource(R.string.forge_work_heart_explore_again)
    }
    ForgeSectionCard {
        ForgeActionBar(
            primaryLabel = composeLabel,
            primaryEnabled = hasIntent,
            busy = busy,
            estimateText = stringResource(R.string.forge_work_request_single),
            onPreview = { onCommand("preview", forgeCmd(action = "compose")) },
            onPrimary = { onCommand("runs", forgeCmd(action = "compose")) },
            secondaryLabel = exploreLabel,
            secondaryEnabled = hasIntent,
            onSecondary = { onCommand("runs", forgeCmd(action = "explore")) },
        )
        if (hasIntent) {
            TextButton(
                onClick = { onCommand("preview", forgeCmd(action = "explore")) },
                enabled = !busy,
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
            ) {
                Text(
                    text = "${stringResource(R.string.forge_work_preview)} · $exploreLabel",
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }
    }

    // 5. Result, Inspiration Traceability, Edit, Cross-scene Trial & Save
    ForgeResultSection(
        method = "heart",
        draft = draft,
        onChange = onChange,
        steps = steps,
        busy = busy,
        onCommand = onCommand,
        onTrial = onTrial,
        reportTabLabelRes = R.string.forge_work_heart_inspiration_tab,
        trialTabLabelRes = R.string.forge_work_heart_trial_tab,
        extraReportContent = {
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (draft.intent.isNotBlank()) {
                        Text(
                            text = draft.intent,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    likedChoices.forEach { choice ->
                        val rNum = choice.stepId?.let { roundIndexById[it] }
                        val piece = choice.stepId?.let { pieceIndex[it to choice.id] }
                        Surface(
                            shape = MaterialTheme.shapes.extraSmall,
                            color = colors.surface,
                            border = BorderStroke(0.5.dp, colors.outlineVariant.copy(alpha = 0.6f)),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(8.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    if (rNum != null) {
                                        CompactInlineTag(
                                            text = stringResource(R.string.forge_work_round_label, rNum),
                                            containerColor = colors.primaryContainer,
                                            contentColor = colors.onPrimaryContainer,
                                        )
                                    }
                                    if (!piece?.trait.isNullOrBlank()) {
                                        Text(
                                            text = piece!!.trait,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                    }
                                }
                                if (!piece?.text.isNullOrBlank()) {
                                    Text(
                                        text = piece!!.text,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                                if (choice.comment.isNotBlank()) {
                                    Text(
                                        text = choice.comment,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.primary,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ForgeHeartPieceCard(
    roundId: String,
    piece: ForgePiece,
    choice: ForgeChoice?,
    onUpdateChoice: (ForgeChoice?) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val liked = choice?.choice == "like"
    val discarded = choice?.choice == "discard"
    var noteOpen by remember(roundId, piece.id) { mutableStateOf(!choice?.comment.isNullOrBlank()) }

    Surface(
        shape = MaterialTheme.shapes.extraSmall,
        color = when {
            liked -> colors.primaryContainer.copy(alpha = 0.35f)
            discarded -> colors.surfaceContainerHighest.copy(alpha = 0.55f)
            else -> colors.surface
        },
        border = BorderStroke(
            width = if (liked) 0.9.dp else 0.5.dp,
            color = if (liked) colors.primary.copy(alpha = 0.6f) else colors.outlineVariant.copy(alpha = 0.6f),
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 9.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (piece.trait.isNotBlank()) {
                Text(
                    text = piece.trait,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = if (liked) colors.primary else colors.onSurfaceVariant,
                )
            }
            SelectionContainer {
                Text(
                    text = piece.text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (discarded) colors.onSurfaceVariant else colors.onSurface,
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                CliChoiceChip(
                    label = stringResource(R.string.forge_work_heart_like),
                    selected = liked,
                    onClick = {
                        if (liked) {
                            onUpdateChoice(null)
                        } else {
                            onUpdateChoice(ForgeChoice(id = piece.id, choice = "like", comment = choice?.comment.orEmpty()))
                        }
                    },
                )
                CliChoiceChip(
                    label = stringResource(R.string.forge_work_heart_discard),
                    selected = discarded,
                    onClick = {
                        if (discarded) {
                            onUpdateChoice(null)
                        } else {
                            onUpdateChoice(ForgeChoice(id = piece.id, choice = "discard", comment = choice?.comment.orEmpty()))
                        }
                    },
                )
                CliChoiceChip(
                    label = stringResource(R.string.forge_work_heart_note),
                    selected = noteOpen || !choice?.comment.isNullOrBlank(),
                    onClick = { noteOpen = !noteOpen },
                )
            }
            if (noteOpen) {
                OutlinedTextField(
                    value = choice?.comment.orEmpty(),
                    onValueChange = { text ->
                        val nextChoiceKind = choice?.choice ?: "like"
                        onUpdateChoice(ForgeChoice(id = piece.id, choice = nextChoiceKind, comment = text))
                    },
                    placeholder = { Text(stringResource(R.string.forge_work_heart_piece_comment_hint)) },
                    minLines = 1,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

// ---- Extract (提炼) ----

@Composable
internal fun ForgeExtractWork(
    draft: ForgeDraft,
    onChange: (ForgeDraft) -> Unit,
    styles: List<DistillStyleSummary>,
    steps: List<ForgeStep>,
    busy: Boolean,
    onCommand: (String, ForgeCommand) -> Unit,
    onExtract: () -> Unit,
    onTrial: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val evidenceSteps = remember(steps) {
        steps.filter { it.kind == "find_evidence" && it.output != null }
    }
    var selectedEvStepId by remember(evidenceSteps.lastOrNull()?.id) {
        mutableStateOf(evidenceSteps.lastOrNull()?.id)
    }
    val activeEvStep = evidenceSteps.firstOrNull { it.id == selectedEvStepId } ?: evidenceSteps.lastOrNull()
    val primaryStyleId = draft.sources.firstOrNull { it.kind == "style" }?.styleId?.takeIf { it.isNotBlank() }

    // 1. Bridge to full legacy extract workspace (books, sampling, AI selection, batching, PDF proofread)
    ForgeSectionCard(highlighted = true) {
        Text(
            text = stringResource(R.string.forge_work_extract_workspace_hint),
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilledTonalButton(
                onClick = onExtract,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Icon(HugeIcons.BookOpen01, null, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(5.dp))
                Text(
                    text = stringResource(R.string.forge_work_extract_open_workspace),
                    style = MaterialTheme.typography.labelLarge,
                )
            }
            if (primaryStyleId != null) {
                TextButton(onClick = { onTrial(primaryStyleId) }) {
                    Text(stringResource(R.string.forge_work_open_trial), style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }

    // 2. Evidence lookup for a style & its authorized materials/jobs
    ForgeSourcesSection(
        title = stringResource(R.string.forge_work_extract_evidence_title),
        sources = draft.sources,
        styles = styles,
        allowMultiple = false,
        allowBookMaterial = true,
        showJobPicker = true,
        onSourcesChange = { onChange(draft.copy(sources = it)) },
    )

    ForgeSectionCard {
        OutlinedTextField(
            value = draft.direction,
            onValueChange = { onChange(draft.copy(direction = it)) },
            placeholder = { Text(stringResource(R.string.forge_work_extract_query_hint)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        ForgeActionBar(
            primaryLabel = stringResource(R.string.forge_work_extract_find),
            primaryEnabled = draft.sources.isNotEmpty(),
            busy = busy,
            estimateText = if (draft.sources.isNotEmpty()) stringResource(R.string.forge_work_request_single) else null,
            onPreview = { onCommand("preview", forgeCmd(action = "find_evidence")) },
            onPrimary = { onCommand("runs", forgeCmd(action = "find_evidence")) },
        )
    }

    // 3. Verified / Unverified evidence results
    if (activeEvStep != null) {
        ForgeSectionCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.forge_work_extract_evidence_title),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                ForgeStatusBadge(status = activeEvStep.status)
            }
            ForgeStepSelectorBar(
                steps = evidenceSteps,
                selectedStepId = activeEvStep.id,
                onSelect = { selectedEvStepId = it },
                labelRes = R.string.forge_work_round_label,
            )
            ForgeStepMetaNotices(step = activeEvStep)
            val items = activeEvStep.output?.items.orEmpty()
            if (items.isEmpty()) {
                Text(
                    text = stringResource(R.string.forge_work_extract_empty_evidence),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            } else {
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items.forEach { item ->
                            Surface(
                                shape = MaterialTheme.shapes.extraSmall,
                                color = colors.surface,
                                border = BorderStroke(0.5.dp, colors.outlineVariant.copy(alpha = 0.6f)),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(9.dp),
                                    verticalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    Text(
                                        text = item.title.ifBlank { item.kind },
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    if (item.reason.isNotBlank()) {
                                        Text(
                                            text = item.reason,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.onSurfaceVariant,
                                        )
                                    }
                                    item.evidence.forEach { ev ->
                                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            ) {
                                                CompactInlineTag(
                                                    text = if (ev.start >= 0 && ev.end > ev.start) {
                                                        stringResource(R.string.forge_work_verified_range, ev.start, ev.end)
                                                    } else {
                                                        stringResource(R.string.forge_work_unverified)
                                                    },
                                                    containerColor = if (ev.start >= 0 && ev.end > ev.start) {
                                                        colors.primaryContainer
                                                    } else {
                                                        colors.errorContainer
                                                    },
                                                    contentColor = if (ev.start >= 0 && ev.end > ev.start) {
                                                        colors.onPrimaryContainer
                                                    } else {
                                                        colors.onErrorContainer
                                                    },
                                                )
                                                item.details["excerptTitle"]?.let { title ->
                                                    Text(
                                                        text = title,
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = colors.onSurfaceVariant,
                                                    )
                                                }
                                            }
                                            if (ev.quote.isNotBlank()) {
                                                Text(
                                                    text = "“${ev.quote}”",
                                                    style = MaterialTheme.typography.bodySmall,
                                                )
                                            }
                                            if (ev.finding.isNotBlank()) {
                                                Text(
                                                    text = ev.finding,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = colors.onSurfaceVariant,
                                                )
                                            }
                                        }
                                    }
                                    ForgeItemDetailsBlock(item = item)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

// ---- Feedback (逆炼) ----

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ForgeFeedbackWork(
    draft: ForgeDraft,
    onChange: (ForgeDraft) -> Unit,
    styles: List<DistillStyleSummary>,
    steps: List<ForgeStep>,
    busy: Boolean,
    onCommand: (String, ForgeCommand) -> Unit,
    onTrial: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val trialService = koinInject<DistillTrialService>()
    val toaster = LocalToaster.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var mode by remember { mutableIntStateOf(0) } // 0 = annotate & revise, 1 = derive_task
    var noteKind by remember { mutableStateOf("comment") } // "comment" | "keep"
    var pendingComment by remember { mutableStateOf("") }
    var editingDerivedTask by remember { mutableStateOf<DistillTrialTask?>(null) }

    val styleSources = remember(draft.sources) { draft.sources.filter { it.kind == "style" } }
    val proseSourceIndex = remember(draft.sources) { draft.sources.indexOfFirst { it.kind == "prose" } }
    val proseSource = if (proseSourceIndex >= 0) draft.sources[proseSourceIndex] else null
    val primaryStyleId = styleSources.firstOrNull()?.styleId?.takeIf { it.isNotBlank() }

    val writeSteps = remember(steps) {
        steps.filter { it.kind in setOf("write", "write_original", "rewrite") && !it.output?.text.isNullOrBlank() }
    }
    var useExternalPassage by remember(writeSteps.isEmpty()) {
        mutableStateOf(
            writeSteps.isEmpty() ||
                (proseSource != null && writeSteps.none { it.output?.text == proseSource.text }),
        )
    }
    var selectedTrialStepId by remember(writeSteps.lastOrNull()?.id) {
        mutableStateOf(writeSteps.lastOrNull()?.id)
    }

    fun updateProseSource(updatedText: String, importedName: String? = null) {
        val nextSources = if (updatedText.isBlank()) {
            if (proseSourceIndex >= 0) {
                draft.sources.filterIndexed { idx, _ -> idx != proseSourceIndex }
            } else {
                draft.sources
            }
        } else if (proseSourceIndex >= 0) {
            draft.sources.mapIndexed { idx, src ->
                if (idx == proseSourceIndex) {
                    src.copy(
                        name = src.name.ifBlank { importedName.orEmpty() },
                        text = updatedText,
                        stepId = null,
                    )
                } else {
                    src
                }
            }
        } else {
            draft.sources + ForgeSource(
                kind = "prose",
                name = importedName.orEmpty(),
                text = updatedText,
                stepId = null,
            )
        }
        onChange(draft.copy(sources = nextSources))
    }

    fun importBookProse(picked: ForgeSource) {
        val importedText = picked.text.trim()
        if (importedText.isEmpty()) return
        val existingText = proseSource?.text.orEmpty()
        val mergedText = if (existingText.isBlank()) {
            importedText
        } else {
            "$existingText\n\n$importedText"
        }
        updateProseSource(mergedText, importedName = picked.name)
    }

    fun addPassageMark(passageText: String, start: Int, end: Int, quote: String) {
        val span = ForgeSpan(
            blockId = "prose",
            start = start,
            end = end,
            quote = quote,
            kind = noteKind,
            comment = pendingComment.trim(),
        )
        if (!useExternalPassage && proseSource?.text != passageText) {
            val nextSources = if (proseSourceIndex >= 0) {
                draft.sources.mapIndexed { idx, src ->
                    if (idx == proseSourceIndex) src.copy(text = passageText, stepId = null) else src
                }
            } else {
                draft.sources + ForgeSource(kind = "prose", text = passageText, stepId = null)
            }
            val retainedMarks = draft.marks.filterNot { it.blockId == "prose" }
            onChange(draft.copy(sources = nextSources, marks = retainedMarks + span))
        } else {
            onChange(draft.copy(marks = draft.marks + span))
        }
        pendingComment = ""
    }

    // Mode switcher
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        CliChoiceChip(
            label = stringResource(R.string.forge_work_feedback_mode_annotate),
            selected = mode == 0,
            onClick = { mode = 0 },
        )
        CliChoiceChip(
            label = stringResource(R.string.forge_work_feedback_mode_derive),
            selected = mode == 1,
            onClick = { mode = 1 },
        )
    }

    if (mode == 0) {
        // Style being adjusted
        ForgeSourcesSection(
            title = stringResource(R.string.forge_work_source_single_title),
            sources = styleSources,
            styles = styles,
            allowMultiple = false,
            onSourcesChange = { nextStyles ->
                val nonStyle = draft.sources.filterNot { it.kind == "style" }
                onChange(draft.copy(sources = nextStyles + nonStyle))
            },
        )

        // Passage to annotate: trial output or external prose
        ForgeSectionCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.forge_work_feedback_passage_source),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                if (useExternalPassage) {
                    CompactInlineTag(
                        text = stringResource(R.string.forge_work_feedback_external_badge),
                        containerColor = colors.tertiaryContainer,
                        contentColor = colors.onTertiaryContainer,
                    )
                }
            }

            if (writeSteps.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    CliChoiceChip(
                        label = stringResource(R.string.forge_work_feedback_use_trial),
                        selected = !useExternalPassage,
                        onClick = { useExternalPassage = false },
                    )
                    CliChoiceChip(
                        label = stringResource(R.string.forge_work_feedback_use_external),
                        selected = useExternalPassage,
                        onClick = { useExternalPassage = true },
                    )
                }
            }

            val passageText: String
            if (useExternalPassage) {
                val currentProse = proseSource?.text.orEmpty()
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    ForgeBookPicker(onPicked = ::importBookProse)
                }
                OutlinedTextField(
                    value = currentProse,
                    onValueChange = { updatedText -> updateProseSource(updatedText) },
                    placeholder = { Text(stringResource(R.string.forge_work_prose_hint)) },
                    minLines = 3,
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth(),
                )
                passageText = currentProse
            } else {
                val chosenTrial = writeSteps.firstOrNull { it.id == selectedTrialStepId } ?: writeSteps.lastOrNull()
                if (writeSteps.size > 1) {
                    ForgeStepSelectorBar(
                        steps = writeSteps,
                        selectedStepId = chosenTrial?.id,
                        onSelect = { selectedTrialStepId = it },
                        labelRes = R.string.forge_work_round_label,
                    )
                }
                passageText = chosenTrial?.output?.text.orEmpty()
            }

            // Sentence & span annotation controls
            if (passageText.isNotBlank()) {
                val sentences = remember(passageText) { splitPassageSentences(passageText) }
                Text(
                    text = stringResource(R.string.forge_work_feedback_tap_sentence),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    CliChoiceChip(
                        label = stringResource(R.string.forge_work_feedback_change),
                        selected = noteKind == "comment",
                        onClick = { noteKind = "comment" },
                    )
                    CliChoiceChip(
                        label = stringResource(R.string.forge_work_feedback_like),
                        selected = noteKind == "keep",
                        onClick = { noteKind = "keep" },
                    )
                }
                OutlinedTextField(
                    value = pendingComment,
                    onValueChange = { pendingComment = it },
                    placeholder = { Text(stringResource(R.string.forge_work_mark_comment_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                val visiblePassageMarks = if (proseSource?.text == passageText) {
                    draft.marks.filter { it.blockId == "prose" }
                } else {
                    emptyList()
                }
                if (sentences.size in 2..20) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        sentences.forEach { seg ->
                            val marked = visiblePassageMarks.any {
                                it.start == seg.start && it.end == seg.end
                            }
                            CliChoiceChip(
                                label = seg.quote.take(24).let { if (seg.quote.length > 24) "$it…" else it },
                                selected = marked,
                                onClick = {
                                    addPassageMark(passageText, seg.start, seg.end, seg.quote)
                                },
                            )
                        }
                    }
                }

                ForgeSpanSelectorBox(
                    text = passageText,
                    spans = visiblePassageMarks,
                    actionButtons = { start, end, quote, clearSelection ->
                        FilledTonalButton(
                            onClick = {
                                addPassageMark(passageText, start, end, quote)
                                clearSelection()
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        ) {
                            Icon(HugeIcons.Tick01, null, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = stringResource(
                                    if (noteKind == "keep") R.string.forge_work_feedback_like
                                    else R.string.forge_work_feedback_change,
                                ),
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    },
                )
            }

            val passageMarks = remember(draft.marks) {
                draft.marks.filter { it.kind == "comment" || it.kind == "keep" }
            }
            if (passageMarks.isNotEmpty()) {
                ForgeSpanChipList(
                    spans = passageMarks,
                    onRemove = { idx ->
                        val target = passageMarks[idx]
                        onChange(draft.copy(marks = draft.marks - target))
                    },
                )
            }

            OutlinedTextField(
                value = draft.feedback,
                onValueChange = { onChange(draft.copy(feedback = it)) },
                placeholder = { Text(stringResource(R.string.forge_work_feedback_overall_hint)) },
                minLines = 2,
                maxLines = 4,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // Optional locks on style blocks
        ForgeMarksSection(
            title = stringResource(R.string.forge_work_locks_title),
            source = styleSources.firstOrNull(),
            marks = draft.marks.filter { it.kind == "lock" },
            allowedKinds = listOf("lock"),
            onMarksChange = { nextLocks ->
                val nonLocks = draft.marks.filterNot { it.kind == "lock" }
                onChange(draft.copy(marks = nonLocks + nextLocks))
            },
        )

        val hasNotesOrFeedback = draft.marks.any { it.kind == "comment" || it.kind == "keep" } ||
            draft.feedback.isNotBlank()
        val canRevise = styleSources.isNotEmpty() && hasNotesOrFeedback
        ForgeSectionCard {
            if (!hasNotesOrFeedback) {
                Text(
                    text = stringResource(R.string.forge_work_feedback_need_input),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                )
            }
            ForgeActionBar(
                primaryLabel = stringResource(R.string.forge_work_feedback_revise),
                primaryEnabled = canRevise,
                busy = busy,
                estimateText = if (canRevise) stringResource(R.string.forge_work_request_single) else null,
                onPreview = { onCommand("preview", forgeCmd(action = "revise")) },
                onPrimary = { onCommand("runs", forgeCmd(action = "revise")) },
            )
        }
    } else {
        // Mode 2: derive_task from prose
        ForgeSectionCard {
            val currentProse = proseSource?.text.orEmpty()
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                ForgeBookPicker(onPicked = ::importBookProse)
            }
            OutlinedTextField(
                value = currentProse,
                onValueChange = { updatedText -> updateProseSource(updatedText) },
                placeholder = { Text(stringResource(R.string.forge_work_prose_hint)) },
                minLines = 4,
                maxLines = 10,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = draft.direction,
                onValueChange = { onChange(draft.copy(direction = it)) },
                placeholder = { Text(stringResource(R.string.forge_work_feedback_derive_req_hint)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            ForgeActionBar(
                primaryLabel = stringResource(R.string.forge_work_feedback_derive_run),
                primaryEnabled = currentProse.isNotBlank(),
                busy = busy,
                estimateText = if (currentProse.isNotBlank()) stringResource(R.string.forge_work_request_single) else null,
                onPreview = { onCommand("preview", forgeCmd(action = "derive_task")) },
                onPrimary = { onCommand("runs", forgeCmd(action = "derive_task")) },
            )
        }

        // Derived tasks output
        val deriveSteps = remember(steps) {
            steps.filter { it.kind == "derive_task" && it.output != null }
        }
        val latestDerive = deriveSteps.lastOrNull()
        val derivedTasks = latestDerive?.output?.tasks.orEmpty()
        if (latestDerive != null) {
            ForgeSectionCard(highlighted = true) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = stringResource(R.string.forge_work_feedback_derived_title),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    ForgeStatusBadge(status = latestDerive.status)
                }
                ForgeStepMetaNotices(step = latestDerive)
                Text(
                    text = stringResource(R.string.forge_work_feedback_focus_note),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                )
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    derivedTasks.forEach { task ->
                        Surface(
                            shape = MaterialTheme.shapes.extraSmall,
                            color = colors.surface,
                            border = BorderStroke(0.5.dp, colors.outlineVariant.copy(alpha = 0.65f)),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(9.dp),
                                verticalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = task.title.ifBlank { task.prompt.take(24) },
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.weight(1f),
                                    )
                                    CompactInlineTag(
                                        text = forgeTaskModeLabel(task.mode),
                                        containerColor = colors.surfaceContainerHighest,
                                        contentColor = colors.onSurfaceVariant,
                                    )
                                }
                                SelectionContainer {
                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(text = task.prompt, style = MaterialTheme.typography.bodySmall)
                                        if (task.material.isNotBlank()) {
                                            Text(
                                                text = task.material,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = colors.onSurfaceVariant,
                                            )
                                        }
                                        if (task.focus.isNotBlank()) {
                                            Text(
                                                text = task.focus,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = colors.primary,
                                            )
                                        }
                                    }
                                }
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    FilledTonalButton(
                                        onClick = {
                                            val added = task.copy(id = Uuid.random().toString(), styleId = null)
                                            onChange(draft.copy(tasks = draft.tasks + added))
                                            toaster.show(context.getString(R.string.forge_work_feedback_use_for_trial), ToastType.Info)
                                        },
                                        contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp),
                                    ) {
                                        Text(stringResource(R.string.forge_work_feedback_use_for_trial), style = MaterialTheme.typography.labelSmall)
                                    }
                                    OutlinedButton(
                                        onClick = { editingDerivedTask = task },
                                        contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp),
                                    ) {
                                        Icon(HugeIcons.PencilEdit01, null, modifier = Modifier.size(13.dp))
                                        Spacer(Modifier.width(3.dp))
                                        Text(stringResource(R.string.forge_work_edit), style = MaterialTheme.typography.labelSmall)
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            scope.launch {
                                                runCatching {
                                                    trialService.saveTask(
                                                        task.copy(
                                                            id = Uuid.random().toString(),
                                                            styleId = null,
                                                            revision = 0,
                                                            builtIn = false,
                                                        ),
                                                    )
                                                }.onSuccess {
                                                    toaster.show(context.getString(R.string.forge_work_task_saved), ToastType.Success)
                                                }.onFailure { err ->
                                                    toaster.show(
                                                        context.getString(R.string.forge_work_task_save_failed, err.message ?: ""),
                                                        ToastType.Error,
                                                    )
                                                }
                                            }
                                        },
                                        contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp),
                                    ) {
                                        Icon(HugeIcons.FloppyDisk, null, modifier = Modifier.size(13.dp))
                                        Spacer(Modifier.width(3.dp))
                                        Text(stringResource(R.string.forge_work_task_save_public), style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // Result panel (for revised candidate + trial + save)
    ForgeResultSection(
        method = "feedback",
        draft = draft,
        onChange = onChange,
        steps = steps,
        busy = busy,
        onCommand = onCommand,
        onTrial = onTrial,
    )

    editingDerivedTask?.let { task ->
        ForgeTaskEditorDialog(
            initial = task,
            styleIdForBank = primaryStyleId,
            onDismiss = { editingDerivedTask = null },
            onConfirm = { edited ->
                val added = edited.copy(id = Uuid.random().toString())
                onChange(draft.copy(tasks = draft.tasks + added))
                editingDerivedTask = null
            },
            onSaveToBank = { toSave, targetStyleId ->
                scope.launch {
                    runCatching {
                        trialService.saveTask(
                            toSave.copy(
                                id = Uuid.random().toString(),
                                styleId = targetStyleId,
                                revision = 0,
                                builtIn = false,
                            ),
                        )
                    }.onSuccess {
                        toaster.show(context.getString(R.string.forge_work_task_saved), ToastType.Success)
                    }.onFailure { err ->
                        toaster.show(
                            context.getString(R.string.forge_work_task_save_failed, err.message ?: ""),
                            ToastType.Error,
                        )
                    }
                }
            },
        )
    }
}

private data class PassageSentence(
    val start: Int,
    val end: Int,
    val quote: String,
)

private val SENTENCE_REGEX = Regex("""[^。！？!?.\n]+[。！？!?.]?""")

private fun splitPassageSentences(text: String): List<PassageSentence> =
    SENTENCE_REGEX.findAll(text).mapNotNull { match ->
        val raw = match.value
        val trimStart = raw.indexOfFirst { !it.isWhitespace() }
        if (trimStart < 0) return@mapNotNull null
        val trimEnd = raw.indexOfLast { !it.isWhitespace() } + 1
        val start = match.range.first + trimStart
        val end = match.range.first + trimEnd
        PassageSentence(start = start, end = end, quote = text.substring(start, end))
    }.toList()
