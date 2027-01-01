package me.rerere.rikkihub.ui.pages.distill

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.FloppyDisk
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillRepository
import me.rerere.rikkihub.data.distill.DistillStyleSummary
import me.rerere.rikkihub.data.distill.DistillTemplate
import me.rerere.rikkihub.data.distill.DistillTemplateLoader
import me.rerere.rikkihub.data.distill.DistillTrialService
import me.rerere.rikkihub.data.distill.DistillTrialTask
import me.rerere.rikkihub.data.distill.ForgeChoice
import me.rerere.rikkihub.data.distill.ForgeCommand
import me.rerere.rikkihub.data.distill.ForgeDraft
import me.rerere.rikkihub.data.distill.ForgePiece
import me.rerere.rikkihub.data.distill.ForgeSource
import me.rerere.rikkihub.data.distill.ForgeSpan
import me.rerere.rikkihub.data.distill.ForgeStep
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.toast.ToastAction
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

// ---- Heart (心炼) ----

private enum class HeartActiveSheet {
    TEMPLATE,
    KEPT,
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun ForgeHeartWork(
    draft: ForgeDraft,
    onChange: (ForgeDraft) -> Unit,
    steps: List<ForgeStep>,
    busy: Boolean,
    onCommand: (String, ForgeCommand) -> Unit,
    onTrial: (String) -> Unit,
    ui: ForgeWorkUi,
) {
    val colors = MaterialTheme.colorScheme
    val repository = koinInject<DistillRepository>()
    val templateLoader = koinInject<DistillTemplateLoader>()
    var templates by remember { mutableStateOf<List<DistillTemplate>>(emptyList()) }
    LaunchedEffect(Unit) {
        templates = try {
            val userTemplates = runCatching { repository.listUserTemplates() }.getOrDefault(emptyList())
            templateLoader.listAllTemplates(userTemplates)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }

    val inputWork = ui.workFor(null)
    val latestExploreAttempt = remember(steps) { steps.latestAttemptOfKinds(setOf("explore")) }
    val exploreSteps = remember(steps) {
        steps.filter {
            it.kind == "explore" &&
                it.status in setOf("done", "partial") &&
                !it.output?.pieces.isNullOrEmpty()
        }
    }
    val activeRound = remember(exploreSteps, inputWork.selectedStepId) {
        inputWork.selectedStepId?.let { id -> exploreSteps.firstOrNull { it.id == id } }
            ?: exploreSteps.lastOrNull()
    }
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
    // Count distinct (stepId, id) across ALL rounds regardless of whether older rounds are hydrated.
    val likedChoices = remember(draft.choices) {
        draft.choices
            .filter { it.choice == "like" }
            .distinctBy { it.stepId to it.id }
    }

    val activeResult = remember(steps, draft.resultId, ui.hydrationStates) {
        steps.resolveTerminalResult(draft, ui.hydrationStates)
    }
    val latestExploreSeq = exploreSteps.maxOfOrNull { it.seq } ?: -1L
    val showResultFirst = steps.isResultStage(activeResult, latestExploreSeq)

    var inputExpanded by remember(showResultFirst) { mutableStateOf(!showResultFirst) }
    var intentEditing by remember(exploreSteps.isEmpty()) { mutableStateOf(exploreSteps.isEmpty()) }
    var customDirectionOpen by remember { mutableStateOf(false) }
    var activeSheet by remember { mutableStateOf<HeartActiveSheet?>(null) }

    val intentFocusRequester = remember { FocusRequester() }
    val intentBringIntoView = remember { BringIntoViewRequester() }

    LaunchedEffect(ui.missingTarget) {
        val target = ui.missingTarget ?: return@LaunchedEffect
        if (target.sectionId == "intent") {
            inputExpanded = true
            intentEditing = true
            intentBringIntoView.bringIntoView()
            runCatching { intentFocusRequester.requestFocus() }
            ui.consumeTarget()
        }
    }

    val currentTemplateName = templates.firstOrNull { it.id == draft.templateId }?.name
        ?: stringResource(R.string.forge_work_template_default)

    fun updateHeartChoice(roundId: String, pieceId: String, nextChoice: ForgeChoice?) {
        val others = draft.choices.filterNot { it.stepId == roundId && it.id == pieceId }
        val updated = if (nextChoice == null) others else others + nextChoice.copy(stepId = roundId)
        onChange(draft.copy(choices = updated))
    }

    val inspirationContent: @Composable () -> Unit = {
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (likedChoices.isNotEmpty()) {
                    Text(
                        text = stringResource(R.string.forge_edit_heart_inspiration_lead),
                        fontSize = 14.5.sp,
                        lineHeight = 22.sp,
                        color = colors.onSurfaceVariant,
                    )
                    likedChoices.forEachIndexed { idx, choice ->
                        if (idx > 0) {
                            HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant)
                        }
                        val rNum = choice.stepId?.let { roundIndexById[it] }
                        val piece = choice.stepId?.let { pieceIndex[it to choice.id] }
                        Column(
                            modifier = Modifier.padding(vertical = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            val meta = buildList {
                                if (rNum != null) add(stringResource(R.string.forge_work_round_label, rNum))
                                if (!piece?.trait.isNullOrBlank()) add(piece!!.trait)
                            }.joinToString(" · ")
                            if (meta.isNotBlank()) {
                                Text(
                                    text = meta,
                                    fontSize = 12.sp,
                                    lineHeight = 17.sp,
                                    color = colors.onSurfaceVariant,
                                )
                            }
                            Text(
                                text = piece?.text?.takeIf { it.isNotBlank() }
                                    ?: stringResource(R.string.forge_edit_heart_unloaded_piece),
                                fontSize = 16.sp,
                                lineHeight = 27.sp,
                                fontFamily = FontFamily.Serif,
                                color = colors.onSurface,
                            )
                            if (choice.comment.isNotBlank()) {
                                Text(
                                    text = choice.comment,
                                    fontSize = 13.sp,
                                    lineHeight = 19.sp,
                                    color = colors.primary,
                                )
                            }
                        }
                    }
                } else if (draft.intent.isNotBlank()) {
                    Text(
                        text = draft.intent,
                        fontSize = 14.5.sp,
                        lineHeight = 23.sp,
                        color = colors.onSurface,
                    )
                }
            }
        }
    }

    val intentInputContent: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ForgeGroupHeader(title = stringResource(R.string.forge_work_heart_intent_label))
            ForgeFilledTextField(
                value = draft.intent,
                onValueChange = { onChange(draft.copy(intent = it)) },
                placeholder = stringResource(R.string.forge_edit_heart_intent_placeholder),
                minLines = 3,
                maxLines = 6,
                focusRequester = intentFocusRequester,
                bringIntoViewRequester = intentBringIntoView,
            )
            if (draft.intent.isBlank()) {
                val examples = listOf(
                    stringResource(R.string.forge_edit_heart_eg_1_label) to
                        stringResource(R.string.forge_edit_heart_eg_1_text),
                    stringResource(R.string.forge_edit_heart_eg_2_label) to
                        stringResource(R.string.forge_edit_heart_eg_2_text),
                    stringResource(R.string.forge_edit_heart_eg_3_label) to
                        stringResource(R.string.forge_edit_heart_eg_3_text),
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    examples.forEach { (label, fullText) ->
                        ForgeCleanChip(
                            label = label,
                            selected = false,
                            onClick = { onChange(draft.copy(intent = fullText)) },
                        )
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            ForgeSettingRow(
                title = stringResource(R.string.forge_edit_heart_format_row),
                value = currentTemplateName,
                showTopDivider = false,
                onClick = { activeSheet = HeartActiveSheet.TEMPLATE },
            )
        }
    }

    val exploreSectionContent: @Composable () -> Unit = {
        if (latestExploreAttempt != null && latestExploreAttempt.status in setOf("failed", "unconfirmed")) {
            ForgeStepErrorBox(step = latestExploreAttempt)
        }
        if (activeRound != null) {
            val roundNum = roundIndexById[activeRound.id] ?: exploreSteps.size
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ForgeGroupHeader(
                    title = stringResource(R.string.forge_edit_heart_pick_title),
                    subtitle = stringResource(R.string.forge_work_round_label, roundNum),
                    actionLabel = if (likedChoices.isNotEmpty()) {
                        stringResource(R.string.forge_edit_heart_kept_summary, likedChoices.size)
                    } else null,
                    onAction = if (likedChoices.isNotEmpty()) {
                        { activeSheet = HeartActiveSheet.KEPT }
                    } else null,
                )
                if (exploreSteps.size > 1) {
                    ForgeStepSelectorBar(
                        steps = exploreSteps,
                        selectedStepId = activeRound.id,
                        onSelect = { id ->
                            ui.updateWork(null) { it.copy(selectedStepId = id) }
                            ui.onAnchor(ForgeAnchor(sectionId = "explore"))
                        },
                        labelRes = R.string.forge_work_round_label,
                    )
                }
                ForgeStepWarningsNotice(step = activeRound)

                val pieces = activeRound.output?.pieces.orEmpty()
                Column {
                    pieces.forEachIndexed { idx, piece ->
                        if (idx > 0) {
                            HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant)
                        }
                        val existing = draft.choices.firstOrNull {
                            it.stepId == activeRound.id && it.id == piece.id
                        }
                        ForgeHeartPieceBlock(
                            roundId = activeRound.id,
                            piece = piece,
                            choice = existing,
                            onUpdateChoice = { next -> updateHeartChoice(activeRound.id, piece.id, next) },
                        )
                    }
                }

                // Next-round direction chips + optional custom direction/feedback (matches app.js case 4)
                val quickDirs = listOf(
                    stringResource(R.string.forge_edit_heart_dir_1),
                    stringResource(R.string.forge_edit_heart_dir_2),
                    stringResource(R.string.forge_edit_heart_dir_3),
                    stringResource(R.string.forge_edit_heart_dir_4),
                )
                val dirTokens = remember(draft.direction) {
                    draft.direction
                        .split("，", ",", "、")
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                }
                val hasCustomDir = remember(dirTokens, quickDirs, draft.feedback) {
                    dirTokens.any { it !in quickDirs } || draft.feedback.isNotBlank()
                }
                ForgeGroupHeader(title = stringResource(R.string.forge_edit_heart_next_dir_title))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    quickDirs.forEach { preset ->
                        val selected = preset in dirTokens
                        ForgeCleanChip(
                            label = preset,
                            selected = selected,
                            onClick = {
                                val nextTokens = if (selected) {
                                    dirTokens.filterNot { it == preset }
                                } else {
                                    dirTokens + preset
                                }
                                onChange(draft.copy(direction = nextTokens.joinToString("，")))
                            },
                        )
                    }
                    ForgeCleanChip(
                        label = stringResource(R.string.forge_edit_heart_dir_custom),
                        selected = customDirectionOpen || hasCustomDir,
                        onClick = { customDirectionOpen = !customDirectionOpen },
                    )
                }
                if (customDirectionOpen || hasCustomDir) {
                    ForgeFilledTextField(
                        value = draft.direction,
                        onValueChange = { onChange(draft.copy(direction = it)) },
                        placeholder = stringResource(R.string.forge_work_heart_direction_hint),
                        singleLine = true,
                    )
                    ForgeFilledTextField(
                        value = draft.feedback,
                        onValueChange = { onChange(draft.copy(feedback = it)) },
                        placeholder = stringResource(R.string.forge_work_heart_feedback_hint),
                        minLines = 1,
                        maxLines = 3,
                    )
                }
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (showResultFirst) {
            ForgeInputSummaryRow(
                text = stringResource(
                    R.string.forge_edit_heart_summary_prefix,
                    draft.intent.ifBlank { stringResource(R.string.forge_edit_result_input_summary) },
                ),
                expanded = inputExpanded,
                onToggle = { inputExpanded = !inputExpanded },
            )
            if (inputExpanded) {
                intentInputContent()
                exploreSectionContent()
            }
            ForgeResultSection(
                method = "heart",
                draft = draft,
                onChange = onChange,
                steps = steps,
                busy = busy,
                onCommand = onCommand,
                onTrial = onTrial,
                reportTabLabelRes = R.string.forge_work_heart_inspiration_tab,
                trialTabLabelRes = R.string.forge_edit_result_tab_trial,
                extraReportContent = inspirationContent,
                ui = ui,
            )
        } else {
            if (exploreSteps.isEmpty() || intentEditing) {
                intentInputContent()
            } else {
                ForgeInputSummaryRow(
                    text = stringResource(
                        R.string.forge_edit_heart_summary_prefix,
                        draft.intent.ifBlank { stringResource(R.string.forge_edit_result_input_summary) },
                    ),
                    expanded = false,
                    onToggle = { intentEditing = true },
                )
            }
            exploreSectionContent()
            if (activeResult != null) {
                ForgeResultSection(
                    method = "heart",
                    draft = draft,
                    onChange = onChange,
                    steps = steps,
                    busy = busy,
                    onCommand = onCommand,
                    onTrial = onTrial,
                    reportTabLabelRes = R.string.forge_work_heart_inspiration_tab,
                    trialTabLabelRes = R.string.forge_edit_result_tab_trial,
                    extraReportContent = inspirationContent,
                    ui = ui,
                )
            }
        }
    }

    // Single ModalBottomSheet at a time
    when (activeSheet) {
        HeartActiveSheet.TEMPLATE -> {
            ForgeHeartTemplateSheet(
                templates = templates,
                selectedTemplateId = draft.templateId,
                onSelect = { tplId ->
                    onChange(draft.copy(templateId = tplId))
                    activeSheet = null
                },
                onDismiss = { activeSheet = null },
            )
        }

        HeartActiveSheet.KEPT -> {
            ForgeHeartKeptSheet(
                likedChoices = likedChoices,
                exploreSteps = exploreSteps,
                roundIndexById = roundIndexById,
                pieceIndex = pieceIndex,
                onJumpRound = { stepId ->
                    ui.updateWork(null) { it.copy(selectedStepId = stepId) }
                    activeSheet = null
                },
                onUnkeep = { choice ->
                    // Cancel keep while preserving non-empty comment.
                    val keptComment = choice.comment.trim()
                    val others = draft.choices.filterNot {
                        it.stepId == choice.stepId && it.id == choice.id
                    }
                    val next = if (keptComment.isNotEmpty()) {
                        others + choice.copy(choice = "", comment = keptComment)
                    } else {
                        others
                    }
                    onChange(draft.copy(choices = next))
                },
                onDismiss = { activeSheet = null },
            )
        }

        null -> Unit
    }
}

@Composable
private fun ForgeHeartTemplateSheet(
    templates: List<DistillTemplate>,
    selectedTemplateId: String?,
    onSelect: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = stringResource(R.string.forge_edit_heart_format_row),
                fontSize = 16.sp,
                lineHeight = 22.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface,
                modifier = Modifier.padding(bottom = 6.dp),
            )
            ForgeTemplateOptionRow(
                label = stringResource(R.string.forge_work_template_default),
                selected = selectedTemplateId.isNullOrBlank(),
                showTopDivider = false,
                onClick = { onSelect(null) },
            )
            templates.forEach { tpl ->
                ForgeTemplateOptionRow(
                    label = tpl.name,
                    selected = selectedTemplateId == tpl.id,
                    showTopDivider = true,
                    onClick = { onSelect(tpl.id) },
                )
            }
        }
    }
}

@Composable
private fun ForgeHeartKeptSheet(
    likedChoices: List<ForgeChoice>,
    exploreSteps: List<ForgeStep>,
    roundIndexById: Map<String, Int>,
    pieceIndex: Map<Pair<String, String>, ForgePiece>,
    onJumpRound: (String) -> Unit,
    onUnkeep: (ForgeChoice) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = stringResource(R.string.forge_edit_heart_kept_sheet_title, likedChoices.size),
                fontSize = 16.sp,
                lineHeight = 22.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface,
                modifier = Modifier.padding(bottom = 4.dp),
            )
            likedChoices.forEachIndexed { idx, choice ->
                if (idx > 0) {
                    HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant)
                }
                val stepId = choice.stepId
                val rNum = stepId?.let { roundIndexById[it] }
                val piece = stepId?.let { pieceIndex[it to choice.id] }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    val header = buildList {
                        if (rNum != null) add(stringResource(R.string.forge_work_round_label, rNum))
                        if (!piece?.trait.isNullOrBlank()) add(piece!!.trait)
                    }.joinToString(" · ")
                    if (header.isNotBlank()) {
                        Text(
                            text = header,
                            fontSize = 12.sp,
                            color = colors.onSurfaceVariant,
                        )
                    }
                    Text(
                        text = piece?.text?.takeIf { it.isNotBlank() }
                            ?: stringResource(R.string.forge_edit_heart_unloaded_piece),
                        fontSize = 15.sp,
                        lineHeight = 23.sp,
                        fontFamily = FontFamily.Serif,
                        color = colors.onSurface,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (choice.comment.isNotBlank()) {
                        Text(
                            text = choice.comment,
                            fontSize = 13.sp,
                            color = colors.primary,
                        )
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (stepId != null && exploreSteps.any { it.id == stepId }) {
                            Text(
                                text = stringResource(R.string.forge_edit_heart_jump_round),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = colors.primary,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(4.dp))
                                    .clickable { onJumpRound(stepId) }
                                    .padding(vertical = 4.dp),
                            )
                        }
                        Text(
                            text = stringResource(R.string.forge_edit_heart_unkeep),
                            fontSize = 13.sp,
                            color = colors.onSurfaceVariant,
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .clickable { onUnkeep(choice) }
                                .padding(vertical = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ForgeTemplateOptionRow(
    label: String,
    selected: Boolean,
    showTopDivider: Boolean,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(modifier = Modifier.fillMaxWidth()) {
        if (showTopDivider) {
            HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant)
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = label,
                fontSize = 14.5.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = if (selected) colors.primary else colors.onSurface,
                modifier = Modifier.weight(1f),
            )
            if (selected) {
                Icon(
                    imageVector = HugeIcons.Tick01,
                    contentDescription = null,
                    tint = colors.primary,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
private fun ForgeHeartPieceBlock(
    roundId: String,
    piece: ForgePiece,
    choice: ForgeChoice?,
    onUpdateChoice: (ForgeChoice?) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val liked = choice?.choice == "like"
    val discarded = choice?.choice == "discard"
    val comment = choice?.comment.orEmpty()
    var noteOpen by remember(roundId, piece.id) { mutableStateOf(comment.isNotBlank()) }

    ForgeSelectionBlockSurface(
        selected = liked,
        onClick = {
            if (liked) {
                // preserve non-empty comment as choice="" when un-keeping.
                if (comment.isNotBlank()) {
                    onUpdateChoice(ForgeChoice(id = piece.id, choice = "", comment = comment, stepId = roundId))
                } else {
                    onUpdateChoice(null)
                }
            } else {
                onUpdateChoice(ForgeChoice(id = piece.id, choice = "like", comment = comment, stepId = roundId))
            }
        },
    ) {
        if (piece.trait.isNotBlank()) {
            Text(
                text = piece.trait,
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = colors.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        SelectionContainer {
            Text(
                text = piece.text,
                fontSize = 16.sp,
                lineHeight = 27.sp,
                fontFamily = FontFamily.Serif,
                color = if (discarded) colors.onSurfaceVariant else colors.onSurface,
            )
        }
        Row(
            modifier = Modifier.padding(top = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(18.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (liked) {
                Text(
                    text = stringResource(R.string.forge_edit_heart_kept),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = colors.primary,
                )
            }
            Text(
                text = stringResource(R.string.forge_edit_heart_dont_want),
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = if (discarded) colors.primary else colors.onSurfaceVariant,
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .clickable {
                        if (discarded) {
                            if (comment.isNotBlank()) {
                                onUpdateChoice(ForgeChoice(id = piece.id, choice = "", comment = comment, stepId = roundId))
                            } else {
                                onUpdateChoice(null)
                            }
                        } else {
                            onUpdateChoice(ForgeChoice(id = piece.id, choice = "discard", comment = comment, stepId = roundId))
                        }
                    }
                    .padding(vertical = 4.dp),
            )
            Text(
                text = stringResource(R.string.forge_edit_heart_write_note),
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = if (noteOpen || comment.isNotBlank()) colors.primary else colors.onSurfaceVariant,
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .clickable { noteOpen = !noteOpen }
                    .padding(vertical = 4.dp),
            )
        }
        if (noteOpen) {
            ForgeFilledTextField(
                value = comment,
                onValueChange = { text ->
                    val existingKind = choice?.choice
                    when {
                        text.isBlank() && existingKind.isNullOrEmpty() -> onUpdateChoice(null)
                        existingKind != null -> onUpdateChoice(
                            ForgeChoice(id = piece.id, choice = existingKind, comment = text, stepId = roundId),
                        )
                        else -> onUpdateChoice(
                            ForgeChoice(id = piece.id, choice = "like", comment = text, stepId = roundId),
                        )
                    }
                },
                placeholder = stringResource(R.string.forge_work_heart_piece_comment_hint),
                minLines = 1,
                maxLines = 3,
            )
        }
    }
}

// ---- Extract (提炼 · 查原句) ----

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ForgeExtractWork(
    draft: ForgeDraft,
    onChange: (ForgeDraft) -> Unit,
    styles: List<DistillStyleSummary>,
    steps: List<ForgeStep>,
    busy: Boolean,
    onCommand: (String, ForgeCommand) -> Unit,
    @Suppress("UNUSED_PARAMETER") onExtract: () -> Unit,
    @Suppress("UNUSED_PARAMETER") onTrial: (String) -> Unit,
    ui: ForgeWorkUi,
) {
    @Suppress("UNUSED_VARIABLE") val unusedBusy = busy
    @Suppress("UNUSED_VARIABLE") val unusedCommand = onCommand
    val colors = MaterialTheme.colorScheme
    val inputWork = ui.workFor(null)
    val latestEvAttempt = remember(steps) { steps.latestAttemptOfKinds(setOf("find_evidence")) }
    val evidenceSteps = remember(steps) {
        steps.filter {
            it.kind == "find_evidence" &&
                it.status in setOf("done", "partial") &&
                it.output != null
        }
    }
    val activeEvStep = remember(evidenceSteps, inputWork.selectedStepId) {
        inputWork.selectedStepId?.let { id -> evidenceSteps.firstOrNull { it.id == id } }
            ?: evidenceSteps.lastOrNull()
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ForgeSourcesSection(
            title = stringResource(R.string.forge_edit_extract_pick_style),
            sources = draft.sources,
            styles = styles,
            allowMultiple = false,
            allowBookMaterial = true,
            showJobPicker = true,
            onSourcesChange = { onChange(draft.copy(sources = it)) },
            ui = ui,
        )

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            ForgeGroupHeader(title = stringResource(R.string.forge_edit_extract_query_title))
            ForgeFilledTextField(
                value = draft.direction,
                onValueChange = { onChange(draft.copy(direction = it)) },
                placeholder = stringResource(R.string.forge_edit_extract_query_placeholder),
                minLines = 2,
                maxLines = 4,
            )
        }

        if (latestEvAttempt != null && latestEvAttempt.status in setOf("failed", "unconfirmed")) {
            ForgeStepErrorBox(step = latestEvAttempt)
        } else if (latestEvAttempt != null && latestEvAttempt.status in setOf("queued", "running")) {
            Text(
                text = stringResource(R.string.forge_edit_step_running_notice),
                fontSize = 13.sp,
                color = colors.onSurfaceVariant,
            )
        }

        if (activeEvStep != null) {
            val assessment = remember(activeEvStep) { activeEvStep.effectiveAssessment() }
            val items = activeEvStep.output?.items.orEmpty()
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ForgeGroupHeader(title = stringResource(R.string.forge_work_extract_evidence_title))
                if (evidenceSteps.size > 1) {
                    ForgeStepSelectorBar(
                        steps = evidenceSteps,
                        selectedStepId = activeEvStep.id,
                        onSelect = { id ->
                            ui.updateWork(null) { it.copy(selectedStepId = id) }
                            ui.onAnchor(ForgeAnchor(sectionId = "evidence"))
                        },
                        labelRes = R.string.forge_work_round_label,
                    )
                }
                ForgeStepWarningsNotice(step = activeEvStep)

                if (items.isEmpty()) {
                    val emptyMsg = when {
                        !assessment.incomplete && activeEvStep.status == "done" ->
                            stringResource(R.string.forge_edit_extract_no_evidence_done)
                        assessment.incomplete ->
                            stringResource(R.string.forge_edit_extract_incomplete)
                        else ->
                            stringResource(R.string.forge_edit_step_unverified_empty)
                    }
                    Text(
                        text = emptyMsg,
                        fontSize = 14.sp,
                        lineHeight = 21.sp,
                        color = colors.onSurfaceVariant,
                    )
                } else {
                    SelectionContainer {
                        Column {
                            items.forEachIndexed { idx, item ->
                                if (idx > 0) {
                                    HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant)
                                }
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 10.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = item.title.ifBlank { stringResource(R.string.forge_edit_extract_verified_quote) },
                                        fontSize = 15.sp,
                                        lineHeight = 21.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = colors.onSurface,
                                    )
                                    if (item.reason.isNotBlank()) {
                                        Text(
                                            text = item.reason,
                                            fontSize = 13.5.sp,
                                            lineHeight = 20.sp,
                                            color = colors.onSurfaceVariant,
                                        )
                                    }
                                    item.evidence.forEach { ev ->
                                        val verified = ev.start >= 0 && ev.end > ev.start
                                        val excerptTitle = item.details["excerptTitle"]?.trim().orEmpty()
                                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                Text(
                                                    text = stringResource(
                                                        if (verified) R.string.forge_edit_extract_verified_quote
                                                        else R.string.forge_edit_extract_unverified_quote,
                                                    ),
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    color = if (verified) colors.primary else colors.onSurfaceVariant,
                                                )
                                                if (excerptTitle.isNotEmpty()) {
                                                    Text(
                                                        text = excerptTitle,
                                                        fontSize = 12.sp,
                                                        color = colors.onSurfaceVariant,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                }
                                            }
                                            if (ev.quote.isNotBlank()) {
                                                Text(
                                                    text = "“${ev.quote}”",
                                                    fontSize = 15.sp,
                                                    lineHeight = 24.sp,
                                                    fontFamily = FontFamily.Serif,
                                                    color = colors.onSurface,
                                                )
                                            }
                                            if (ev.finding.isNotBlank() && ev.finding != item.reason) {
                                                Text(
                                                    text = ev.finding,
                                                    fontSize = 13.sp,
                                                    lineHeight = 19.sp,
                                                    color = colors.onSurfaceVariant,
                                                )
                                            }
                                        }
                                    }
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

private data class PassageSentence(
    val start: Int,
    val end: Int,
    val quote: String,
    val hasParagraphBreakBefore: Boolean,
)

private val SENTENCE_REGEX = Regex("""[^。！？!?.\n]+[。！？!?.]?""")

private fun splitPassageSentences(text: String): List<PassageSentence> {
    val result = ArrayList<PassageSentence>()
    var prevEnd = 0
    for (match in SENTENCE_REGEX.findAll(text)) {
        val raw = match.value
        val trimStart = raw.indexOfFirst { !it.isWhitespace() }
        if (trimStart < 0) continue
        val trimEnd = raw.indexOfLast { !it.isWhitespace() } + 1
        val start = match.range.first + trimStart
        val end = match.range.first + trimEnd
        val gap = if (result.isEmpty()) "" else text.substring(prevEnd, start)
        val hasBlankLine = gap.count { it == '\n' } >= 2
        result.add(
            PassageSentence(
                start = start,
                end = end,
                quote = text.substring(start, end),
                hasParagraphBreakBefore = hasBlankLine,
            ),
        )
        prevEnd = end
    }
    return result
}

private fun ForgeSpan.markKey(): String =
    "$blockId|$start|$end|$quote|$kind|${comment.trim()}"

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun ForgeFeedbackWork(
    draft: ForgeDraft,
    onChange: (ForgeDraft) -> Unit,
    styles: List<DistillStyleSummary>,
    steps: List<ForgeStep>,
    busy: Boolean,
    onCommand: (String, ForgeCommand) -> Unit,
    onTrial: (String) -> Unit,
    ui: ForgeWorkUi,
) {
    val colors = MaterialTheme.colorScheme
    val pickBg = forgePickTint()
    val trialService = koinInject<DistillTrialService>()
    val settings = LocalSettings.current
    val toaster = LocalToaster.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val inputWork = ui.workFor(null)
    val styleSources = remember(draft.sources) { draft.sources.filter { it.kind == "style" } }
    val proseSourceIndex = remember(draft.sources) { draft.sources.indexOfFirst { it.kind == "prose" } }
    val proseSource = if (proseSourceIndex >= 0) draft.sources[proseSourceIndex] else null
    val primaryStyleId = styleSources.firstOrNull()?.styleId?.takeIf { it.isNotBlank() }

    val writeSteps = remember(steps) {
        steps.filter {
            it.kind in setOf("write", "write_original", "rewrite") &&
                it.status in setOf("done", "partial") &&
                !it.output?.text.isNullOrBlank()
        }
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
    val chosenTrial = remember(writeSteps, selectedTrialStepId) {
        writeSteps.firstOrNull { it.id == selectedTrialStepId } ?: writeSteps.lastOrNull()
    }
    val chosenTrialIndex = remember(writeSteps, chosenTrial) {
        val idx = writeSteps.indexOfFirst { it.id == chosenTrial?.id }
        if (idx >= 0) idx + 1 else 1
    }

    val passageText = if (useExternalPassage) {
        proseSource?.text.orEmpty()
    } else {
        chosenTrial?.output?.text.orEmpty()
    }

    // Compute sentence ranges on a background dispatcher preserving original UTF-16 offsets.
    val sentences by produceState(initialValue = emptyList<PassageSentence>(), key1 = passageText) {
        value = if (passageText.isBlank()) {
            emptyList()
        } else {
            withContext(Dispatchers.Default) { splitPassageSentences(passageText) }
        }
    }

    val activeResult = remember(steps, draft.resultId, ui.hydrationStates) {
        steps.resolveTerminalResult(draft, ui.hydrationStates)
    }
    val latestReviseAttempt = remember(steps) { steps.latestAttemptOfKinds(setOf("revise")) }
    val latestDeriveAttempt = remember(steps) { steps.latestAttemptOfKinds(setOf("derive_task")) }
    val latestDerive = remember(steps) {
        steps.lastOrNull { it.kind == "derive_task" && it.status in setOf("done", "partial") && it.output != null }
    }

    var inputExpanded by remember(activeResult != null) { mutableStateOf(activeResult == null) }
    var editingWholePassage by remember { mutableStateOf(false) }
    var passagePickerOpen by remember { mutableStateOf(false) }
    var freeSelectOpen by remember { mutableStateOf(false) }
    var deriveOpen by remember(latestDerive != null) { mutableStateOf(latestDerive != null) }
    var locksOpen by remember { mutableStateOf(false) }
    var activeSentenceKey by remember(passageText) { mutableStateOf<String?>(null) }
    var customInputForKey by remember(passageText) { mutableStateOf<String?>(null) }
    var editingExistingMark by remember(passageText) { mutableStateOf<ForgeSpan?>(null) }
    var visibleSentenceCount by remember(passageText) { mutableIntStateOf(80) }
    var editingDerivedTask by remember { mutableStateOf<DistillTrialTask?>(null) }

    val passageBringIntoView = remember { BringIntoViewRequester() }
    val passageFocusRequester = remember { FocusRequester() }
    val feedbackBringIntoView = remember { BringIntoViewRequester() }
    val feedbackFocusRequester = remember { FocusRequester() }

    LaunchedEffect(ui.missingTarget) {
        val target = ui.missingTarget ?: return@LaunchedEffect
        when (target.sectionId) {
            "sources" -> {
                // Expand input so mounted ForgeSourcesSection(ui = ui) scrolls, opens picker, and consumes target.
                inputExpanded = true
            }
            "passage" -> {
                inputExpanded = true
                if (passageText.isBlank()) editingWholePassage = true
                passageBringIntoView.bringIntoView()
                if (passageText.isBlank()) runCatching { passageFocusRequester.requestFocus() }
                ui.consumeTarget()
            }
            "feedback" -> {
                inputExpanded = true
                if (passageText.isNotBlank()) {
                    passageBringIntoView.bringIntoView()
                } else {
                    feedbackBringIntoView.bringIntoView()
                    runCatching { feedbackFocusRequester.requestFocus() }
                }
                ui.consumeTarget()
            }
        }
    }

    // Reuse LocalSettings.current.notePresets plus writing-specific presets from app.js case 6.
    val quickPresets = buildList<String> {
        val userPresets = settings.notePresets
        if (userPresets != null) {
            userPresets.forEach { preset ->
                val text = preset.content.trim().ifEmpty { preset.title.trim() }
                if (text.isNotEmpty() && text !in this) add(text)
            }
        } else {
            add(stringResource(R.string.forge_edit_feedback_preset_1))
            add(stringResource(R.string.forge_edit_feedback_preset_2))
            add(stringResource(R.string.forge_edit_feedback_preset_3))
            add(stringResource(R.string.note_preset_plain))
        }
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
        val mergedText = if (existingText.isBlank()) importedText else "$existingText\n\n$importedText"
        useExternalPassage = true
        updateProseSource(mergedText, importedName = picked.name)
    }

    fun syncSourcesForPassage(text: String): List<ForgeSource> {
        if (!useExternalPassage && proseSource?.text != text) {
            return if (proseSourceIndex >= 0) {
                draft.sources.mapIndexed { idx, src ->
                    if (idx == proseSourceIndex) src.copy(text = text, stepId = null) else src
                }
            } else {
                draft.sources + ForgeSource(kind = "prose", text = text, stepId = null)
            }
        }
        return draft.sources
    }

    // Re-anchor marks when switching passage source; deduplicate identical marks on toggle with Undo.
    fun togglePassageMark(
        text: String,
        start: Int,
        end: Int,
        quote: String,
        kind: String,
        comment: String,
        replaceTarget: ForgeSpan? = null,
    ) {
        val trimmedComment = comment.trim()
        val nextSources = syncSourcesForPassage(text)
        val sourceChanged = !useExternalPassage && proseSource?.text != text
        val baseMarks = if (sourceChanged) {
            draft.marks.filterNot { it.blockId == "prose" }
        } else {
            draft.marks
        }
        val prevMarks = draft.marks

        if (replaceTarget != null) {
            val targetKey = replaceTarget.markKey()
            val cleaned = baseMarks.filterNot { it.markKey() == targetKey }
            val nextMarks = if (kind == "comment" && trimmedComment.isEmpty()) {
                cleaned
            } else {
                cleaned + ForgeSpan(
                    blockId = "prose",
                    start = start,
                    end = end,
                    quote = quote,
                    kind = kind,
                    comment = trimmedComment,
                )
            }
            onChange(draft.copy(sources = nextSources, marks = nextMarks))
            return
        }

        val candidate = ForgeSpan(
            blockId = "prose",
            start = start,
            end = end,
            quote = quote,
            kind = kind,
            comment = trimmedComment,
        )
        val key = candidate.markKey()
        val existingMatches = baseMarks.filter { it.markKey() == key }
        if (existingMatches.isNotEmpty()) {
            val nextMarks = baseMarks.filterNot { it.markKey() == key }
            onChange(draft.copy(sources = nextSources, marks = nextMarks))
            toaster.show(
                message = context.getString(R.string.forge_edit_feedback_removed_mark),
                type = ToastType.Info,
                action = ToastAction(context.getString(R.string.forge_edit_feedback_undo)) {
                    onChange(draft.copy(marks = prevMarks))
                },
            )
        } else {
            onChange(draft.copy(sources = nextSources, marks = baseMarks + candidate))
        }
    }

    val visiblePassageMarks = remember(draft.marks, proseSource?.text, passageText) {
        if (proseSource?.text == passageText) {
            draft.marks
                .filter { it.blockId == "prose" && it.kind in setOf("comment", "keep", "delete") }
                .distinctBy { it.markKey() }
        } else {
            emptyList()
        }
    }
    val lockMarks = remember(draft.marks) { draft.marks.filter { it.kind == "lock" } }
    val allNoteMarksCount = remember(draft.marks) {
        draft.marks
            .filter { it.kind in setOf("comment", "keep", "delete") || it.comment.isNotBlank() }
            .distinctBy { it.markKey() }
            .size
    }

    val editorSection: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            ForgeSourcesSection(
                title = stringResource(R.string.forge_work_source_single_title),
                sources = styleSources,
                styles = styles,
                allowMultiple = false,
                onSourcesChange = { nextStyles ->
                    val nonStyle = draft.sources.filterNot { it.kind == "style" }
                    onChange(draft.copy(sources = nextStyles + nonStyle))
                },
                ui = ui,
            )

            // SINGLE passage display
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .bringIntoViewRequester(passageBringIntoView),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (passageText.isBlank() || editingWholePassage) {
                    ForgeGroupHeader(
                        title = stringResource(R.string.forge_work_feedback_passage_source),
                        actionLabel = if (passageText.isNotBlank()) {
                            stringResource(R.string.forge_edit_result_editing_done)
                        } else null,
                        onAction = if (passageText.isNotBlank()) {
                            { editingWholePassage = false }
                        } else null,
                    )
                    if (useExternalPassage && passageText.isNotBlank()) {
                        Text(
                            text = stringResource(R.string.forge_work_feedback_external_badge),
                            fontSize = 12.sp,
                            color = colors.onSurfaceVariant,
                        )
                    }
                    ForgeFilledTextField(
                        value = proseSource?.text.orEmpty(),
                        onValueChange = { updated ->
                            useExternalPassage = true
                            updateProseSource(updated)
                        },
                        placeholder = stringResource(R.string.forge_edit_feedback_paste_or_book),
                        minLines = 4,
                        maxLines = 10,
                        focusRequester = passageFocusRequester,
                    )
                    ForgeBookPicker(onPicked = ::importBookProse)
                } else {
                    ForgeGroupHeader(
                        title = stringResource(R.string.forge_edit_feedback_tap_title),
                        actionLabel = if (useExternalPassage) {
                            stringResource(R.string.forge_work_edit)
                        } else null,
                        onAction = if (useExternalPassage) {
                            { editingWholePassage = true }
                        } else null,
                    )
                    if (useExternalPassage) {
                        Text(
                            text = stringResource(R.string.forge_work_feedback_external_badge),
                            fontSize = 12.sp,
                            color = colors.onSurfaceVariant,
                        )
                    }

                    val sentenceRanges = remember(sentences) {
                        sentences.mapTo(HashSet(sentences.size)) { it.start to it.end }
                    }
                    val shownSentences = remember(sentences, visibleSentenceCount) {
                        sentences.take(visibleSentenceCount)
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        shownSentences.forEach { seg ->
                            val segKey = "${seg.start}:${seg.end}"
                            val segMarks = visiblePassageMarks.filter {
                                it.start == seg.start && it.end == seg.end && it.quote == seg.quote
                            }
                            ForgeFeedbackSentenceItem(
                                sentence = seg,
                                marks = segMarks,
                                isExpanded = activeSentenceKey == segKey,
                                customOpen = customInputForKey == segKey,
                                pendingComment = inputWork.pendingComment,
                                hasEditingTarget = editingExistingMark != null,
                                quickPresets = quickPresets,
                                pickBg = pickBg,
                                onToggleExpand = {
                                    if (activeSentenceKey == segKey) {
                                        activeSentenceKey = null
                                        customInputForKey = null
                                        editingExistingMark = null
                                    } else {
                                        activeSentenceKey = segKey
                                        customInputForKey = null
                                        editingExistingMark = null
                                        ui.onAnchor(ForgeAnchor(sectionId = "passage"))
                                    }
                                },
                                onToggleLike = {
                                    togglePassageMark(passageText, seg.start, seg.end, seg.quote, "keep", "")
                                },
                                onTogglePreset = { preset ->
                                    togglePassageMark(passageText, seg.start, seg.end, seg.quote, "comment", preset)
                                },
                                onToggleCustom = { firstCommentMark ->
                                    if (customInputForKey == segKey) {
                                        customInputForKey = null
                                        editingExistingMark = null
                                    } else {
                                        customInputForKey = segKey
                                        editingExistingMark = firstCommentMark
                                        if (firstCommentMark != null && inputWork.pendingComment.isBlank()) {
                                            ui.updateWork(null) {
                                                it.copy(pendingComment = firstCommentMark.comment)
                                            }
                                        }
                                    }
                                },
                                onPendingCommentChange = { next ->
                                    ui.updateWork(null) { it.copy(pendingComment = next) }
                                },
                                onCommitCustom = {
                                    togglePassageMark(
                                        text = passageText,
                                        start = seg.start,
                                        end = seg.end,
                                        quote = seg.quote,
                                        kind = "comment",
                                        comment = inputWork.pendingComment,
                                        replaceTarget = editingExistingMark,
                                    )
                                    ui.updateWork(null) { it.copy(pendingComment = "") }
                                    customInputForKey = null
                                    editingExistingMark = null
                                },
                            )
                        }

                        val remaining = sentences.size - shownSentences.size
                        if (remaining > 0) {
                            Text(
                                text = stringResource(R.string.forge_edit_feedback_show_more, remaining),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = colors.primary,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(4.dp))
                                    .clickable { visibleSentenceCount += 80 }
                                    .padding(vertical = 8.dp),
                            )
                        }
                    }

                    // Show non-sentence (arbitrary span) annotations cleanly so none are hidden.
                    val nonSentenceMarks = remember(visiblePassageMarks, sentenceRanges) {
                        visiblePassageMarks.filter { (it.start to it.end) !in sentenceRanges }
                    }
                    if (nonSentenceMarks.isNotEmpty()) {
                        ForgeGroupHeader(
                            title = stringResource(R.string.forge_edit_feedback_other_marks, nonSentenceMarks.size),
                        )
                        ForgeSpanChipList(
                            spans = nonSentenceMarks,
                            onRemove = { idx ->
                                val target = nonSentenceMarks[idx]
                                val prevMarks = draft.marks
                                val key = target.markKey()
                                onChange(draft.copy(marks = draft.marks.filterNot { it.markKey() == key }))
                                toaster.show(
                                    message = context.getString(R.string.forge_edit_feedback_removed_mark),
                                    type = ToastType.Info,
                                    action = ToastAction(context.getString(R.string.forge_edit_feedback_undo)) {
                                        onChange(draft.copy(marks = prevMarks))
                                    },
                                )
                            },
                        )
                    }

                    // On-demand arbitrary span selector (does NOT duplicate passage unless user expands it)
                    ForgeSettingRow(
                        title = stringResource(R.string.forge_edit_feedback_free_select),
                        showTopDivider = true,
                        onClick = { freeSelectOpen = !freeSelectOpen },
                    )
                    if (freeSelectOpen) {
                        ForgeSpanSelectorBox(
                            text = passageText,
                            spans = visiblePassageMarks,
                            actionButtons = { start, end, quote, clearSelection ->
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    ForgeCleanChip(
                                        label = stringResource(R.string.forge_work_feedback_like),
                                        selected = false,
                                        onClick = {
                                            togglePassageMark(passageText, start, end, quote, "keep", "")
                                            clearSelection()
                                        },
                                    )
                                    ForgeCleanChip(
                                        label = stringResource(R.string.forge_work_feedback_change),
                                        selected = false,
                                        onClick = {
                                            togglePassageMark(
                                                passageText,
                                                start,
                                                end,
                                                quote,
                                                "comment",
                                                inputWork.pendingComment,
                                            )
                                            ui.updateWork(null) { it.copy(pendingComment = "") }
                                            clearSelection()
                                        },
                                    )
                                }
                            },
                        )
                    }
                }
            }

            // Overall feedback input
            ForgeFilledTextField(
                value = draft.feedback,
                onValueChange = { onChange(draft.copy(feedback = it)) },
                placeholder = stringResource(R.string.forge_work_feedback_overall_hint),
                minLines = 2,
                maxLines = 4,
                focusRequester = feedbackFocusRequester,
                bringIntoViewRequester = feedbackBringIntoView,
            )

            // Action setting rows (matches app.js case 6)
            Column {
                val passageLabel = if (useExternalPassage) {
                    stringResource(R.string.forge_edit_feedback_passage_external)
                } else {
                    stringResource(R.string.forge_edit_feedback_passage_trial, chosenTrialIndex)
                }
                ForgeSettingRow(
                    title = stringResource(R.string.forge_edit_feedback_change_passage),
                    value = passageLabel,
                    showTopDivider = true,
                    onClick = { passagePickerOpen = !passagePickerOpen },
                )
                if (passagePickerOpen) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 8.dp, bottom = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (writeSteps.isNotEmpty()) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                writeSteps.forEachIndexed { idx, step ->
                                    ForgeCleanChip(
                                        label = stringResource(R.string.forge_edit_feedback_passage_trial, idx + 1),
                                        selected = !useExternalPassage && chosenTrial?.id == step.id,
                                        onClick = {
                                            useExternalPassage = false
                                            selectedTrialStepId = step.id
                                            editingWholePassage = false
                                            passagePickerOpen = false
                                        },
                                    )
                                }
                            }
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            ForgeCleanChip(
                                label = stringResource(R.string.forge_edit_feedback_edit_passage),
                                selected = useExternalPassage && editingWholePassage,
                                onClick = {
                                    useExternalPassage = true
                                    editingWholePassage = true
                                    passagePickerOpen = false
                                },
                            )
                            ForgeBookPicker(
                                onPicked = { picked ->
                                    importBookProse(picked)
                                    editingWholePassage = false
                                    passagePickerOpen = false
                                },
                            )
                        }
                    }
                }
                ForgeSettingRow(
                    title = stringResource(R.string.forge_edit_feedback_derive_row),
                    showTopDivider = true,
                    onClick = { deriveOpen = !deriveOpen },
                )
                if (styleSources.isNotEmpty() || lockMarks.isNotEmpty()) {
                    ForgeSettingRow(
                        title = stringResource(R.string.forge_edit_feedback_locks_row),
                        value = if (lockMarks.isNotEmpty()) {
                            stringResource(R.string.forge_edit_feedback_locks_count, lockMarks.size)
                        } else {
                            stringResource(R.string.forge_work_none)
                        },
                        showTopDivider = true,
                        onClick = { locksOpen = !locksOpen },
                    )
                }
            }

            if (locksOpen) {
                ForgeMarksSection(
                    title = stringResource(R.string.forge_edit_feedback_locks_row),
                    source = styleSources.firstOrNull(),
                    marks = lockMarks,
                    allowedKinds = listOf("lock"),
                    onMarksChange = { nextLocks ->
                        val nonLocks = draft.marks.filterNot { it.kind == "lock" }
                        onChange(draft.copy(marks = nonLocks + nextLocks))
                    },
                )
            }

            if (deriveOpen) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ForgeGroupHeader(title = stringResource(R.string.forge_edit_feedback_derive_title))
                    ForgeFilledTextField(
                        value = draft.direction,
                        onValueChange = { onChange(draft.copy(direction = it)) },
                        placeholder = stringResource(R.string.forge_work_feedback_derive_req_hint),
                        singleLine = true,
                    )
                    if (latestDeriveAttempt != null && latestDeriveAttempt.status in setOf("failed", "unconfirmed")) {
                        ForgeStepErrorBox(step = latestDeriveAttempt)
                    }
                    if (latestDerive != null) {
                        val derivedTasks = latestDerive.output?.tasks.orEmpty()
                        ForgeStepWarningsNotice(step = latestDerive)
                        if (derivedTasks.isEmpty()) {
                            Text(
                                text = stringResource(R.string.forge_edit_feedback_derive_empty),
                                fontSize = 13.5.sp,
                                color = colors.onSurfaceVariant,
                            )
                        } else {
                            derivedTasks.forEachIndexed { idx, task ->
                                if (idx > 0) {
                                    HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant)
                                }
                                ForgeDerivedTaskRow(
                                    task = task,
                                    onAddToTrial = {
                                        val added = task.copy(id = Uuid.random().toString(), styleId = null)
                                        onChange(draft.copy(tasks = draft.tasks + added))
                                        toaster.show(
                                            context.getString(R.string.forge_work_feedback_use_for_trial),
                                            ToastType.Info,
                                        )
                                    },
                                    onEdit = {
                                        editingDerivedTask = task
                                    },
                                    onSavePublic = {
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
                                                toaster.show(
                                                    context.getString(R.string.forge_work_task_saved),
                                                    ToastType.Success,
                                                )
                                            }.onFailure {
                                                toaster.show(
                                                    context.getString(R.string.forge_edit_feedback_save_failed),
                                                    ToastType.Error,
                                                )
                                            }
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }

            if (latestReviseAttempt != null && latestReviseAttempt.status in setOf("failed", "unconfirmed")) {
                ForgeStepErrorBox(step = latestReviseAttempt)
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (activeResult != null) {
            val styleName = styleSources.firstOrNull()?.let { forgeSourceDisplayName(it, styles) }
                ?: stringResource(R.string.forge_edit_result_input_summary)
            val summaryText = if (allNoteMarksCount > 0) {
                "$styleName · ${stringResource(R.string.forge_work_marks_count, allNoteMarksCount)}"
            } else {
                styleName
            }
            ForgeInputSummaryRow(
                text = summaryText,
                expanded = inputExpanded,
                onToggle = { inputExpanded = !inputExpanded },
            )
            if (inputExpanded) {
                editorSection()
            }
            ForgeResultSection(
                method = "feedback",
                draft = draft,
                onChange = onChange,
                steps = steps,
                busy = busy,
                onCommand = onCommand,
                onTrial = onTrial,
                reportTabLabelRes = R.string.forge_edit_result_tab_changed,
                trialTabLabelRes = R.string.forge_edit_result_tab_trial,
                ui = ui,
            )
        } else {
            editorSection()
        }
    }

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
                    }.onFailure {
                        toaster.show(
                            context.getString(R.string.forge_edit_feedback_save_failed),
                            ToastType.Error,
                        )
                    }
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ForgeFeedbackSentenceItem(
    sentence: PassageSentence,
    marks: List<ForgeSpan>,
    isExpanded: Boolean,
    customOpen: Boolean,
    pendingComment: String,
    hasEditingTarget: Boolean,
    quickPresets: List<String>,
    pickBg: Color,
    onToggleExpand: () -> Unit,
    onToggleLike: () -> Unit,
    onTogglePreset: (String) -> Unit,
    onToggleCustom: (ForgeSpan?) -> Unit,
    onPendingCommentChange: (String) -> Unit,
    onCommitCustom: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    if (sentence.hasParagraphBreakBefore) {
        Spacer(Modifier.height(10.dp))
    }
    val hasMarks = marks.isNotEmpty()
    val hasKeep = marks.any { it.kind == "keep" && it.comment.isBlank() }
    val firstCommentMark = marks.firstOrNull { it.kind == "comment" }
    val barColor = if (hasMarks) colors.primary else Color.Transparent

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(4.dp))
            .then(if (isExpanded || hasMarks) Modifier.background(pickBg) else Modifier)
            .drawBehind {
                if (hasMarks) {
                    drawRect(
                        color = barColor,
                        topLeft = Offset.Zero,
                        size = Size(3.dp.toPx(), size.height),
                    )
                }
            }
            .clickable(onClick = onToggleExpand)
            .padding(start = 10.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(
            text = sentence.quote,
            fontSize = 16.sp,
            lineHeight = 27.sp,
            fontFamily = FontFamily.Serif,
            color = colors.onSurface,
        )
        if (hasMarks) {
            val summary = marks.joinToString(" · ") { mark ->
                when {
                    mark.kind == "keep" && mark.comment.isBlank() ->
                        context.getString(R.string.forge_work_feedback_like)
                    mark.kind == "keep" ->
                        "${context.getString(R.string.forge_work_feedback_like)}：${mark.comment}"
                    mark.comment.isNotBlank() -> mark.comment
                    else -> context.getString(R.string.forge_work_feedback_change)
                }
            }
            Text(
                text = summary,
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
                color = colors.primary,
            )
        }
    }

    if (isExpanded) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 11.dp, top = 6.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ForgeCleanChip(
                    label = stringResource(R.string.forge_work_feedback_like),
                    selected = hasKeep,
                    onClick = onToggleLike,
                )
                quickPresets.forEach { preset ->
                    val active = marks.any {
                        it.kind == "comment" && it.comment.trim() == preset
                    }
                    ForgeCleanChip(
                        label = preset,
                        selected = active,
                        onClick = { onTogglePreset(preset) },
                    )
                }
                ForgeCleanChip(
                    label = stringResource(R.string.forge_edit_feedback_custom_note),
                    selected = customOpen,
                    onClick = { onToggleCustom(firstCommentMark) },
                )
            }

            if (customOpen) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ForgeFilledTextField(
                        value = pendingComment,
                        onValueChange = onPendingCommentChange,
                        placeholder = stringResource(R.string.forge_work_mark_comment_hint),
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    val canCommit = pendingComment.isNotBlank() || hasEditingTarget
                    Text(
                        text = stringResource(R.string.forge_work_done),
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (canCommit) colors.primary else colors.onSurfaceVariant,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable(enabled = canCommit, onClick = onCommitCustom)
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ForgeDerivedTaskRow(
    task: DistillTrialTask,
    onAddToTrial: () -> Unit,
    onEdit: () -> Unit,
    onSavePublic: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = task.title.ifBlank { task.prompt.take(24) },
                fontSize = 15.sp,
                lineHeight = 21.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = forgeTaskModeLabel(task.mode),
                fontSize = 12.sp,
                color = colors.onSurfaceVariant,
            )
        }
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = task.prompt,
                    fontSize = 14.sp,
                    lineHeight = 21.sp,
                    color = colors.onSurface,
                )
                if (task.material.isNotBlank()) {
                    Text(
                        text = task.material,
                        fontSize = 13.5.sp,
                        lineHeight = 20.sp,
                        color = colors.onSurfaceVariant,
                    )
                }
                if (task.focus.isNotBlank()) {
                    Text(
                        text = task.focus,
                        fontSize = 12.5.sp,
                        lineHeight = 18.sp,
                        color = colors.primary,
                    )
                }
            }
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            ForgeCleanChip(
                label = stringResource(R.string.forge_work_feedback_use_for_trial),
                selected = false,
                onClick = onAddToTrial,
            )
            OutlinedButton(
                onClick = onEdit,
                contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp),
            ) {
                Icon(HugeIcons.PencilEdit01, null, modifier = Modifier.size(13.dp))
                Spacer(Modifier.width(3.dp))
                Text(stringResource(R.string.forge_work_edit), fontSize = 12.5.sp)
            }
            OutlinedButton(
                onClick = onSavePublic,
                contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp),
            ) {
                Icon(HugeIcons.FloppyDisk, null, modifier = Modifier.size(13.dp))
                Spacer(Modifier.width(3.dp))
                Text(stringResource(R.string.forge_work_task_save_public), fontSize = 12.5.sp)
            }
        }
    }
}
