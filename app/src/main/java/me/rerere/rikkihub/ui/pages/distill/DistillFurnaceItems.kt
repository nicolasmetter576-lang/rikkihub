package me.rerere.rikkihub.ui.pages.distill

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Clipboard
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.FileImport
import me.rerere.hugeicons.stroke.Lock
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillFurnaceAction
import me.rerere.rikkihub.data.distill.DistillFurnaceEngine
import me.rerere.rikkihub.data.distill.DistillFurnaceInput
import me.rerere.rikkihub.data.distill.DistillFurnaceInputPart
import me.rerere.rikkihub.data.distill.DistillFurnaceItem
import me.rerere.rikkihub.data.distill.DistillFurnaceItemKind
import me.rerere.rikkihub.data.distill.DistillFurnaceLock
import me.rerere.rikkihub.data.distill.DistillFurnaceNotice
import me.rerere.rikkihub.data.distill.DistillFurnaceNoticeKind
import me.rerere.rikkihub.data.distill.DistillFurnaceOutputLock
import me.rerere.rikkihub.data.distill.DistillFurnacePart
import me.rerere.rikkihub.data.distill.DistillFurnaceRecipe
import me.rerere.rikkihub.data.distill.DistillFurnaceRole
import me.rerere.rikkihub.data.distill.DistillFurnaceTarget
import me.rerere.rikkihub.data.distill.DistillStyleSummary
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.Slider
import me.rerere.rikkihub.ui.components.ui.Switch
import me.rerere.rikkihub.ui.components.ui.SwitchSize
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import kotlin.math.roundToInt

@Composable
internal fun furnaceItemKindLabel(kind: DistillFurnaceItemKind): String = stringResource(
    when (kind) {
        DistillFurnaceItemKind.STYLE -> R.string.distill_furnace_kind_style
        DistillFurnaceItemKind.BLOCK -> R.string.distill_furnace_kind_block
        DistillFurnaceItemKind.EXCERPT -> R.string.distill_furnace_kind_excerpt
        DistillFurnaceItemKind.TEXT -> R.string.distill_furnace_kind_text
    },
)

@Composable
internal fun furnaceNoticeText(
    notice: DistillFurnaceNotice,
    itemTitle: String,
): String = stringResource(
    when (notice.kind) {
        DistillFurnaceNoticeKind.UPDATED -> R.string.distill_furnace_notice_updated
        DistillFurnaceNoticeKind.SOURCE_DELETED -> R.string.distill_furnace_notice_source_deleted
        DistillFurnaceNoticeKind.NOT_FINALIZED -> R.string.distill_furnace_notice_not_finalized
        DistillFurnaceNoticeKind.BLOCK_MISSING -> R.string.distill_furnace_notice_block_missing
        DistillFurnaceNoticeKind.LOCK_LOST -> R.string.distill_furnace_notice_lock_lost
        DistillFurnaceNoticeKind.LOCKS_INACTIVE -> R.string.distill_furnace_notice_locks_inactive
    },
    itemTitle,
)

/**
 * One material row in the Furnace input list:
 * - Compact single-block summary with name, kind, target block, lock/role badges, weight slider (1-100),
 *   numeric weight input (1-100), and actual percentage.
 * - Tapping the name expands inline to inspect text, select spans to lock, toggle whole-block lock,
 *   reassign target block, write item-specific notes, and toggle fixed vs follow-finalized.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FurnaceMaterialRow(
    item: DistillFurnaceItem,
    targets: List<DistillFurnaceTarget>,
    focusedTargetId: String?,
    targetBadgeText: String,
    isUnassignedHighlight: Boolean,
    weight: Int,
    percent: Int?,
    role: DistillFurnaceRole?,
    expanded: Boolean,
    notices: List<DistillFurnaceNotice>,
    onToggleExpand: () -> Unit,
    onWeightChange: (Int) -> Unit,
    onTargetChange: (partId: String, targetId: String?) -> Unit,
    onLockWholeChange: (partId: String, locked: Boolean) -> Unit,
    onAddLock: (partId: String, start: Int, end: Int) -> Unit,
    onRemoveLock: (partId: String, lockId: String) -> Unit,
    onEditCustomText: (partId: String, text: String) -> Unit,
    onRequirementChange: (String) -> Unit,
    onFollowChange: (Boolean) -> Unit,
    onOpenManualSplit: (() -> Unit)?,
    onOpenAiSplit: (() -> Unit)?,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val relevantParts = remember(item.parts, focusedTargetId) {
        if (focusedTargetId != null) {
            item.parts.filter { it.targetId == focusedTargetId }.ifEmpty { item.parts }
        } else {
            item.parts
        }
    }
    val title = remember(item, relevantParts, context) { resolveFurnaceItemTitle(item.copy(parts = relevantParts), context) }
    val hasWholeLock = relevantParts.any { it.lockWhole }
    val partialLockCount = relevantParts.sumOf { it.locks.size }
    val isLocked = hasWholeLock || partialLockCount > 0

    Surface(
        shape = MaterialTheme.shapes.small,
        color = colors.surfaceContainerLow,
        border = when {
            isUnassignedHighlight -> BorderStroke(0.8.dp, colors.error.copy(alpha = 0.55f))
            expanded -> BorderStroke(0.8.dp, colors.primary.copy(alpha = 0.45f))
            else -> BorderStroke(0.5.dp, colors.outlineVariant.copy(alpha = 0.6f))
        },
        modifier = modifier
            .fillMaxWidth()
            .testTag("furnace_item_${item.id}_${focusedTargetId ?: "all"}"),
    ) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                // Header row: Name (click to expand), kind, target, lock indicator, expand chevron.
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.extraSmall)
                        .clickable(onClick = onToggleExpand)
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    CompactInlineTag(
                        text = furnaceItemKindLabel(item.kind),
                        containerColor = colors.surfaceContainerHighest,
                        contentColor = colors.onSurfaceVariant,
                    )
                    if (item.follow) {
                        CompactInlineTag(
                            text = stringResource(R.string.distill_furnace_mode_follow),
                            containerColor = colors.primaryContainer.copy(alpha = 0.7f),
                            contentColor = colors.onPrimaryContainer,
                        )
                    }
                    CompactInlineTag(
                        text = targetBadgeText,
                        containerColor = if (isUnassignedHighlight) {
                            colors.errorContainer
                        } else {
                            colors.secondaryContainer.copy(alpha = 0.65f)
                        },
                        contentColor = if (isUnassignedHighlight) {
                            colors.onErrorContainer
                        } else {
                            colors.onSecondaryContainer
                        },
                    )
                    if (isLocked) {
                        val lockDesc = if (hasWholeLock) {
                            stringResource(R.string.distill_furnace_locked_whole_badge)
                        } else {
                            stringResource(R.string.distill_furnace_locked_spans_count, partialLockCount)
                        }
                        Icon(
                            imageVector = HugeIcons.Lock,
                            contentDescription = lockDesc,
                            tint = colors.primary,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                    Icon(
                        imageVector = if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                        contentDescription = null,
                        tint = colors.onSurfaceVariant,
                        modifier = Modifier.size(15.dp),
                    )
                }

                // Optional secondary badges: role (reference / unused) or item requirement preview
                if (role == DistillFurnaceRole.REFERENCE || role == DistillFurnaceRole.UNUSED || item.requirement.isNotBlank()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (role == DistillFurnaceRole.REFERENCE) {
                            CompactInlineTag(
                                text = stringResource(R.string.distill_furnace_role_reference),
                                containerColor = colors.tertiaryContainer.copy(alpha = 0.7f),
                                contentColor = colors.onTertiaryContainer,
                            )
                        } else if (role == DistillFurnaceRole.UNUSED) {
                            CompactInlineTag(
                                text = stringResource(R.string.distill_furnace_role_unused),
                                containerColor = colors.surfaceContainerHighest,
                                contentColor = colors.onSurfaceVariant,
                            )
                        }
                        if (item.requirement.isNotBlank() && !expanded) {
                            Text(
                                text = item.requirement,
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                // Weight slider (1..100) + numeric input (1..100) + actual percent
                WeightControlRow(
                    weight = weight,
                    percent = percent,
                    enabled = role != DistillFurnaceRole.UNUSED,
                    onWeightChange = onWeightChange,
                )

                // Expanded inline details: original text, span locks, whole lock, target, requirement, follow
                if (expanded) {
                    HorizontalDivider(
                        color = colors.outlineVariant.copy(alpha = 0.5f),
                        modifier = Modifier.padding(vertical = 2.dp),
                    )
                    ExpandedMaterialDetails(
                        item = item,
                        targets = targets,
                        focusedTargetId = focusedTargetId,
                        notices = notices,
                        onTargetChange = onTargetChange,
                        onLockWholeChange = onLockWholeChange,
                        onAddLock = onAddLock,
                        onRemoveLock = onRemoveLock,
                        onEditCustomText = onEditCustomText,
                        onRequirementChange = onRequirementChange,
                        onFollowChange = onFollowChange,
                        onOpenManualSplit = onOpenManualSplit,
                        onOpenAiSplit = onOpenAiSplit,
                        onRemove = onRemove,
                    )
                }
            }
        }
    }
}

@Composable
private fun WeightControlRow(
    weight: Int,
    percent: Int?,
    enabled: Boolean,
    onWeightChange: (Int) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var textValue by remember(weight) { mutableStateOf(weight.toString()) }
    var focused by remember { mutableStateOf(false) }

    LaunchedEffect(weight, focused) {
        if (!focused && textValue != weight.toString()) {
            textValue = weight.toString()
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Slider(
            value = weight.toFloat(),
            onValueChange = { raw ->
                val v = raw.roundToInt().coerceIn(DistillFurnaceEngine.MIN_WEIGHT, DistillFurnaceEngine.MAX_WEIGHT)
                if (v != weight) onWeightChange(v)
            },
            valueRange = DistillFurnaceEngine.MIN_WEIGHT.toFloat()..DistillFurnaceEngine.MAX_WEIGHT.toFloat(),
            enabled = enabled,
            modifier = Modifier
                .weight(1f)
                .height(28.dp),
        )
        Box(
            modifier = Modifier
                .width(44.dp)
                .height(28.dp)
                .clip(MaterialTheme.shapes.extraSmall)
                .background(colors.surface)
                .border(0.65.dp, colors.outlineVariant, MaterialTheme.shapes.extraSmall)
                .padding(horizontal = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            BasicTextField(
                value = textValue,
                onValueChange = { raw ->
                    val digits = raw.filter { it.isDigit() }.take(3)
                    textValue = digits
                    digits.toIntOrNull()?.let { num ->
                        val clamped = num.coerceIn(DistillFurnaceEngine.MIN_WEIGHT, DistillFurnaceEngine.MAX_WEIGHT)
                        if (clamped != weight) onWeightChange(clamped)
                    }
                },
                enabled = enabled,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                textStyle = MaterialTheme.typography.labelMedium.copy(
                    color = if (enabled) colors.onSurface else colors.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    fontWeight = FontWeight.Medium,
                ),
                cursorBrush = SolidColor(colors.primary),
                modifier = Modifier
                    .fillMaxWidth()
                    .onFocusChanged { state ->
                        focused = state.isFocused
                        if (!state.isFocused) {
                            val parsed = textValue.toIntOrNull()
                                ?.coerceIn(DistillFurnaceEngine.MIN_WEIGHT, DistillFurnaceEngine.MAX_WEIGHT)
                                ?: weight
                            textValue = parsed.toString()
                            if (parsed != weight) onWeightChange(parsed)
                        }
                    },
            )
        }
        Text(
            text = percent?.let { stringResource(R.string.distill_furnace_percent, it) } ?: "—",
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = if (percent != null && enabled) colors.primary else colors.onSurfaceVariant,
            textAlign = TextAlign.End,
            modifier = Modifier.widthIn(min = 38.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ExpandedMaterialDetails(
    item: DistillFurnaceItem,
    targets: List<DistillFurnaceTarget>,
    focusedTargetId: String?,
    notices: List<DistillFurnaceNotice>,
    onTargetChange: (partId: String, targetId: String?) -> Unit,
    onLockWholeChange: (partId: String, locked: Boolean) -> Unit,
    onAddLock: (partId: String, start: Int, end: Int) -> Unit,
    onRemoveLock: (partId: String, lockId: String) -> Unit,
    onEditCustomText: (partId: String, text: String) -> Unit,
    onRequirementChange: (String) -> Unit,
    onFollowChange: (Boolean) -> Unit,
    onOpenManualSplit: (() -> Unit)?,
    onOpenAiSplit: (() -> Unit)?,
    onRemove: () -> Unit,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val itemTitle = remember(item, context) { resolveFurnaceItemTitle(item, context) }

    val initialPartId = remember(item.id, focusedTargetId) {
        if (focusedTargetId != null) {
            item.parts.firstOrNull { it.targetId == focusedTargetId }?.id ?: item.parts.firstOrNull()?.id
        } else {
            item.parts.firstOrNull()?.id
        }
    }
    var selectedPartId by remember(item.id, focusedTargetId) { mutableStateOf(initialPartId) }
    val activePart = item.parts.firstOrNull { it.id == selectedPartId } ?: item.parts.firstOrNull()

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Notices targeting this item
        notices.forEach { notice ->
            Surface(
                shape = MaterialTheme.shapes.extraSmall,
                color = colors.tertiaryContainer.copy(alpha = 0.65f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = furnaceNoticeText(notice, itemTitle),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onTertiaryContainer,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                )
            }
        }

        // Part selector strip when a material has multiple parts (e.g., whole Style)
        if (item.parts.size > 1) {
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                items(item.parts, key = { it.id }) { part ->
                    val target = targets.firstOrNull { it.id == part.targetId }
                    val partLabel = target?.let { resolveFurnaceTargetLabel(it, context) }
                        ?: part.title.ifBlank { stringResource(R.string.distill_furnace_unassigned) }
                    val lockSuffix = when {
                        part.lockWhole -> " · " + stringResource(R.string.distill_furnace_source_locked)
                        part.locks.isNotEmpty() -> " · " + stringResource(R.string.distill_furnace_locked_spans_count, part.locks.size)
                        else -> ""
                    }
                    CliChoiceChip(
                        label = "$partLabel$lockSuffix",
                        selected = activePart?.id == part.id,
                        onClick = { selectedPartId = part.id },
                    )
                }
            }
        }

        if (activePart != null) {
            FurnacePartDetailEditor(
                item = item,
                part = activePart,
                targets = targets,
                onTargetChange = { targetId -> onTargetChange(activePart.id, targetId) },
                onLockWholeChange = { locked -> onLockWholeChange(activePart.id, locked) },
                onAddLock = { s, e -> onAddLock(activePart.id, s, e) },
                onRemoveLock = { lockId -> onRemoveLock(activePart.id, lockId) },
                onEditCustomText = { text -> onEditCustomText(activePart.id, text) },
            )
        }

        // Item-level requirement
        OutlinedTextField(
            value = item.requirement,
            onValueChange = onRequirementChange,
            label = { Text(stringResource(R.string.distill_furnace_item_req_label)) },
            placeholder = { Text(stringResource(R.string.distill_furnace_item_req_hint)) },
            minLines = 1,
            maxLines = 3,
            modifier = Modifier.fillMaxWidth(),
        )

        // Fixed vs Follow finalized
        if (DistillFurnaceEngine.canFollow(item.kind) && item.origin != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    CliChoiceChip(
                        label = stringResource(R.string.distill_furnace_mode_fixed),
                        selected = !item.follow,
                        onClick = { if (item.follow) onFollowChange(false) },
                    )
                    CliChoiceChip(
                        label = stringResource(R.string.distill_furnace_mode_follow),
                        selected = item.follow,
                        onClick = { if (!item.follow) onFollowChange(true) },
                    )
                }
            }
        } else {
            Text(
                text = stringResource(R.string.distill_furnace_fixed_only_hint),
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
            )
        }

        // Bottom inline actions (split unassigned custom text / remove material)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FlowRow(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (onOpenManualSplit != null) {
                    OutlinedButton(
                        onClick = onOpenManualSplit,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Text(stringResource(R.string.distill_furnace_manual_split), style = MaterialTheme.typography.labelMedium)
                    }
                }
                if (onOpenAiSplit != null) {
                    OutlinedButton(
                        onClick = onOpenAiSplit,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Icon(HugeIcons.Sparkles, null, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.distill_furnace_ai_split), style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
            TextButton(
                onClick = onRemove,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
            ) {
                Icon(HugeIcons.Delete01, null, tint = colors.error, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(4.dp))
                Text(
                    text = stringResource(R.string.distill_furnace_remove_item),
                    color = colors.error,
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FurnacePartDetailEditor(
    item: DistillFurnaceItem,
    part: DistillFurnacePart,
    targets: List<DistillFurnaceTarget>,
    onTargetChange: (String?) -> Unit,
    onLockWholeChange: (Boolean) -> Unit,
    onAddLock: (Int, Int) -> Unit,
    onRemoveLock: (String) -> Unit,
    onEditCustomText: (String) -> Unit,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    var targetMenuOpen by remember(part.id) { mutableStateOf(false) }
    var editingText by remember(part.id) { mutableStateOf(false) }
    var textFieldValue by remember(part.id) {
        mutableStateOf(TextFieldValue(text = part.text, selection = TextRange.Zero))
    }
    LaunchedEffect(part.text) {
        if (textFieldValue.text != part.text) {
            val s = textFieldValue.selection.start.coerceIn(0, part.text.length)
            val e = textFieldValue.selection.end.coerceIn(0, part.text.length)
            textFieldValue = TextFieldValue(text = part.text, selection = TextRange(s, e))
        }
    }

    val currentTargetLabel = remember(part.targetId, targets, context) {
        targets.firstOrNull { it.id == part.targetId }?.let { resolveFurnaceTargetLabel(it, context) }
            ?: context.getString(R.string.distill_furnace_unassigned)
    }
    val useRangeForWhole = item.kind == DistillFurnaceItemKind.EXCERPT || part.targetId == null
    val wholeChecked = if (useRangeForWhole) {
        part.text.isNotEmpty() && part.locks.any { it.start == 0 && it.end == part.text.length }
    } else {
        part.lockWhole
    }

    val highlightColor = colors.primaryContainer.copy(alpha = 0.65f)
    val lockHighlightTransformation = remember(part.locks, part.text, highlightColor) {
        VisualTransformation { incoming ->
            if (part.locks.isEmpty() || incoming.text != part.text) {
                TransformedText(incoming, OffsetMapping.Identity)
            } else {
                val styled = buildAnnotatedString {
                    append(incoming.text)
                    part.locks.forEach { lock ->
                        val s = lock.start.coerceIn(0, incoming.text.length)
                        val e = lock.end.coerceIn(s, incoming.text.length)
                        if (s < e) {
                            addStyle(SpanStyle(background = highlightColor), s, e)
                        }
                    }
                }
                TransformedText(styled, OffsetMapping.Identity)
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // Origin attribution for excerpts
        if (item.kind == DistillFurnaceItemKind.EXCERPT && item.origin != null && item.origin.styleName.isNotBlank()) {
            Text(
                text = stringResource(R.string.distill_furnace_origin_label, item.origin.styleName),
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
            )
        }

        // Target block selector + whole lock switch on a compact responsive row
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box {
                Surface(
                    onClick = { targetMenuOpen = true },
                    shape = MaterialTheme.shapes.extraSmall,
                    color = colors.surface,
                    border = BorderStroke(0.65.dp, colors.outlineVariant),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = "${stringResource(R.string.distill_furnace_target_block)}：$currentTargetLabel",
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Icon(HugeIcons.ArrowDown01, null, modifier = Modifier.size(13.dp))
                    }
                }
                DropdownMenu(
                    expanded = targetMenuOpen,
                    onDismissRequest = { targetMenuOpen = false },
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.distill_furnace_unassigned)) },
                        onClick = {
                            targetMenuOpen = false
                            onTargetChange(null)
                        },
                    )
                    targets.forEach { target ->
                        DropdownMenuItem(
                            text = { Text(resolveFurnaceTargetLabel(target, context)) },
                            onClick = {
                                targetMenuOpen = false
                                onTargetChange(target.id)
                            },
                        )
                    }
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = stringResource(
                        if (useRangeForWhole) R.string.distill_furnace_lock_all_excerpt
                        else R.string.distill_furnace_lock_whole,
                    ),
                    style = MaterialTheme.typography.labelMedium,
                )
                Switch(
                    checked = wholeChecked,
                    onCheckedChange = onLockWholeChange,
                    size = SwitchSize.Small,
                    contentDescription = stringResource(R.string.distill_furnace_lock_whole),
                )
            }
        }

        // Text viewer / span selection lock area
        val hasSelection = !editingText && !textFieldValue.selection.collapsed
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = stringResource(R.string.distill_furnace_lock_selection_hint),
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            if (item.kind == DistillFurnaceItemKind.TEXT) {
                TextButton(
                    onClick = { editingText = !editingText },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    modifier = Modifier.height(26.dp),
                ) {
                    Icon(HugeIcons.PencilEdit01, null, modifier = Modifier.size(13.dp))
                    Spacer(Modifier.width(3.dp))
                    Text(
                        text = stringResource(
                            if (editingText) R.string.distill_furnace_done_edit_text
                            else R.string.distill_furnace_edit_text,
                        ),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }

        val textStyle = MaterialTheme.typography.bodySmall.copy(
            fontSize = 13.5.sp,
            lineHeight = 20.sp,
            color = colors.onSurface,
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp, max = 180.dp)
                .clip(MaterialTheme.shapes.small)
                .background(colors.surface)
                .border(0.65.dp, colors.outlineVariant, MaterialTheme.shapes.small)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 9.dp, vertical = 7.dp),
        ) {
            BasicTextField(
                value = textFieldValue,
                onValueChange = { incoming ->
                    if (editingText) {
                        textFieldValue = incoming
                        if (incoming.text != part.text) {
                            onEditCustomText(incoming.text)
                        }
                    } else {
                        // Read-only mode: keep exact UTF-16 selection handles without modifying text.
                        textFieldValue = textFieldValue.copy(selection = incoming.selection)
                    }
                },
                readOnly = !editingText,
                textStyle = textStyle,
                cursorBrush = SolidColor(colors.primary),
                visualTransformation = if (editingText) VisualTransformation.None else lockHighlightTransformation,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("furnace_part_text_${part.id}"),
            )
        }

        // Lock selected text button (appears immediately when user selects a range)
        if (!editingText && hasSelection) {
            val selMin = textFieldValue.selection.min.coerceIn(0, part.text.length)
            val selMax = textFieldValue.selection.max.coerceIn(selMin, part.text.length)
            val snippet = part.text.substring(selMin, selMax)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = snippet,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                FilledTonalButton(
                    onClick = {
                        onAddLock(selMin, selMax)
                        textFieldValue = textFieldValue.copy(selection = TextRange(selMax))
                    },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    modifier = Modifier.testTag("furnace_lock_selection_btn_${part.id}"),
                ) {
                    Icon(HugeIcons.Lock, null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.distill_furnace_lock_selection), style = MaterialTheme.typography.labelMedium)
                }
            }
        }

        // Existing partial lock chips (removable)
        if (part.locks.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                part.locks.forEach { lock ->
                    LockedSpanChip(
                        lock = lock,
                        onRemove = { onRemoveLock(lock.id) },
                    )
                }
            }
        }
    }
}

@Composable
private fun LockedSpanChip(
    lock: DistillFurnaceLock,
    onRemove: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onRemove,
        shape = MaterialTheme.shapes.extraSmall,
        color = colors.primaryContainer.copy(alpha = 0.75f),
        contentColor = colors.onPrimaryContainer,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(HugeIcons.Lock, null, modifier = Modifier.size(11.dp))
            Text(
                text = lock.text.replace('\n', ' '),
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 180.dp),
            )
            Icon(HugeIcons.Cancel01, null, modifier = Modifier.size(11.dp))
        }
    }
}

/**
 * Inline conflict selector shown ONLY on a target that has 2+ whole-block locks (including output locks).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FurnaceWholeLockConflictCard(
    target: DistillFurnaceTarget,
    recipe: DistillFurnaceRecipe,
    action: DistillFurnaceAction,
    onChoose: (keepLockId: String?, keepAll: Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val allLocks = remember(recipe, target.id) { DistillFurnaceEngine.wholeLocks(recipe, target.id) }
    if (allLocks.size <= 1) return

    val isUnresolved = action == DistillFurnaceAction.CONFLICT
    val itemById = remember(recipe.items) { recipe.items.associateBy { it.id } }

    fun lockDisplayName(lock: DistillFurnaceEngine.WholeLock): String {
        val item = lock.itemId?.let { itemById[it] }
        return if (item != null) resolveFurnaceItemTitle(item, context)
        else context.getString(R.string.distill_furnace_output_lock_badge)
    }

    Surface(
        shape = MaterialTheme.shapes.small,
        color = if (isUnresolved) colors.errorContainer.copy(alpha = 0.6f)
        else colors.secondaryContainer.copy(alpha = 0.5f),
        border = BorderStroke(
            width = 0.8.dp,
            color = if (isUnresolved) colors.error.copy(alpha = 0.55f) else colors.outlineVariant,
        ),
        modifier = modifier
            .fillMaxWidth()
            .testTag("furnace_conflict_${target.id}"),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.Alert02,
                    contentDescription = null,
                    tint = if (isUnresolved) colors.error else colors.primary,
                    modifier = Modifier.size(15.dp),
                )
                Text(
                    text = stringResource(R.string.distill_furnace_conflict_title),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = if (isUnresolved) colors.onErrorContainer else colors.onSecondaryContainer,
                )
            }
            Text(
                text = stringResource(R.string.distill_furnace_conflict_desc),
                style = MaterialTheme.typography.bodySmall,
                color = if (isUnresolved) colors.onErrorContainer else colors.onSurfaceVariant,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                allLocks.forEach { lock ->
                    val name = lockDisplayName(lock)
                    CliChoiceChip(
                        label = stringResource(R.string.distill_furnace_conflict_keep_item, name),
                        selected = !target.keepAllLocks && target.keepLockId == lock.id,
                        onClick = { onChoose(lock.id, false) },
                    )
                }
                CliChoiceChip(
                    label = stringResource(R.string.distill_furnace_conflict_keep_all),
                    selected = target.keepAllLocks,
                    onClick = { onChoose(null, true) },
                )
            }
        }
    }
}

@Composable
internal fun FurnaceOutputLockRow(
    outputLock: DistillFurnaceOutputLock,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = MaterialTheme.shapes.small,
        color = colors.primaryContainer.copy(alpha = 0.4f),
        border = BorderStroke(0.65.dp, colors.primary.copy(alpha = 0.45f)),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(HugeIcons.Lock, null, tint = colors.primary, modifier = Modifier.size(15.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(R.string.distill_furnace_output_lock_badge),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.primary,
                )
                Text(
                    text = outputLock.text,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            TextButton(
                onClick = onRemove,
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
            ) {
                Text(
                    text = stringResource(R.string.distill_furnace_remove_output_lock),
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }
    }
}

/**
 * Sheet to pick whole styles or individual blocks from the style library to add to the furnace.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FurnaceLibraryPickerSheet(
    styles: List<DistillStyleSummary>,
    onAddInputs: (List<DistillFurnaceInput>) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val pickedBlocks = remember { mutableStateListOf<Pair<String, String>>() }
    var search by remember { mutableStateOf("") }
    val filtered = remember(styles, search) {
        val q = search.trim().lowercase()
        if (q.isEmpty()) styles
        else styles.filter { s ->
            s.name.lowercase().contains(q) || s.tags.any { it.lowercase().contains(q) }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(horizontal = AppSpacing.md, vertical = AppSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.distill_furnace_add_from_library),
                    style = MaterialTheme.typography.compactSheetTitle,
                )
                if (styles.size > 5) {
                    OutlinedTextField(
                        value = search,
                        onValueChange = { search = it },
                        placeholder = { Text(stringResource(R.string.distill_search_hint)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (filtered.isEmpty()) {
                    Text(
                        text = stringResource(R.string.distill_furnace_library_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 20.dp),
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        filtered.forEach { style ->
                            val usableBlocks = style.blocks.filter { it.hasContent }
                            val styleTitle = style.name.ifBlank { stringResource(R.string.distill_untitled) }
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Text(
                                            text = styleTitle,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        OutlinedButton(
                                            onClick = {
                                                onAddInputs(
                                                    listOf(
                                                        DistillFurnaceInput(
                                                            kind = DistillFurnaceItemKind.STYLE,
                                                            styleId = style.id,
                                                        ),
                                                    ),
                                                )
                                                onDismiss()
                                            },
                                            enabled = usableBlocks.isNotEmpty(),
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                        ) {
                                            Text(
                                                text = stringResource(R.string.distill_furnace_add_whole_style),
                                                style = MaterialTheme.typography.labelMedium,
                                            )
                                        }
                                    }
                                    if (usableBlocks.isNotEmpty()) {
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            usableBlocks.forEach { block ->
                                                val pair = style.id to block.id
                                                val selected = pair in pickedBlocks
                                                val blockLabel = block.title.ifBlank {
                                                    distillBuiltInBlockLabelRes(block.key)?.let { stringResource(it) }
                                                        ?: stringResource(R.string.distill_untitled)
                                                }
                                                CliChoiceChip(
                                                    label = blockLabel,
                                                    selected = selected,
                                                    onClick = {
                                                        if (selected) pickedBlocks.remove(pair)
                                                        else pickedBlocks.add(pair)
                                                    },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = AppSpacing.xs),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onDismiss) {
                        Text(stringResource(R.string.distill_cancel))
                    }
                    if (pickedBlocks.isNotEmpty()) {
                        Spacer(Modifier.width(8.dp))
                        Button(
                            onClick = {
                                val styleById = styles.associateBy { it.id }
                                val grouped = LinkedHashMap<String, MutableList<String>>()
                                for ((sId, bId) in pickedBlocks) {
                                    grouped.getOrPut(sId) { mutableListOf() }.add(bId)
                                }
                                val inputs = grouped.flatMap { (sId, bIds) ->
                                    val style = styleById[sId]
                                    val available = style?.blocks
                                        ?.filter { it.enabled && it.hasContent }
                                        ?.map { it.id }
                                        ?.toSet()
                                        .orEmpty()
                                    val uniquePicked = bIds.distinct()
                                    if (available.size > 1 && uniquePicked.toSet() == available) {
                                        listOf(DistillFurnaceInput(kind = DistillFurnaceItemKind.STYLE, styleId = sId))
                                    } else {
                                        uniquePicked.map { bId ->
                                            DistillFurnaceInput(
                                                kind = DistillFurnaceItemKind.BLOCK,
                                                styleId = sId,
                                                blockId = bId,
                                            )
                                        }
                                    }
                                }
                                onAddInputs(inputs)
                                onDismiss()
                            },
                        ) {
                            Text(stringResource(R.string.distill_furnace_add_picked_blocks, pickedBlocks.size))
                        }
                    }
                }
            }
        }
    }
}

private data class ManualSplitSegment(
    val text: String,
    val targetIndex: Int?, // null = unassigned, otherwise index in targets
)

/**
 * Sheet to paste/type custom prompt text, optionally read from a text file via a page-level
 * launcher, add directly, split manually by paragraph, or hand off to D's [TextSplitSheet].
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FurnaceCustomTextSheet(
    targets: List<DistillFurnaceTarget>,
    initialTitle: String = "",
    initialText: String = "",
    startInManualSplit: Boolean = false,
    importedFileTitle: String? = null,
    importedFileText: String? = null,
    onConsumeImportedFile: () -> Unit = {},
    onRequestReadTextFile: () -> Unit,
    onConfirmParts: (title: String, parts: List<DistillFurnaceInputPart>) -> Unit,
    onRequestAiSplit: (title: String, text: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var title by remember { mutableStateOf(initialTitle) }
    var text by remember { mutableStateOf(initialText) }
    var directTargetIdx by remember { mutableStateOf<Int?>(null) }
    var targetMenuOpen by remember { mutableStateOf(false) }
    var manualMode by remember { mutableStateOf(startInManualSplit) }
    val manualSegments = remember {
        mutableStateListOf<ManualSplitSegment>().apply {
            if (startInManualSplit && initialText.isNotBlank()) {
                addAll(splitParagraphsForManual(initialText))
            }
        }
    }

    LaunchedEffect(importedFileText) {
        if (!importedFileText.isNullOrBlank()) {
            text = importedFileText
            if (title.isBlank() && !importedFileTitle.isNullOrBlank()) {
                title = importedFileTitle.substringBeforeLast('.')
            }
            onConsumeImportedFile()
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(horizontal = AppSpacing.md, vertical = AppSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(
                        if (manualMode) R.string.distill_furnace_manual_split_title
                        else R.string.distill_furnace_add_custom_text,
                    ),
                    style = MaterialTheme.typography.compactSheetTitle,
                )

                if (!manualMode) {
                    OutlinedTextField(
                        value = title,
                        onValueChange = { title = it },
                        placeholder = { Text(stringResource(R.string.distill_furnace_custom_title_hint)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedButton(
                            onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                val clipText = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                                if (clipText.isNotBlank()) {
                                    text = if (text.isBlank()) clipText else "$text\n$clipText"
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        ) {
                            Icon(HugeIcons.Clipboard, null, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.distill_furnace_paste), style = MaterialTheme.typography.labelMedium)
                        }
                        OutlinedButton(
                            onClick = onRequestReadTextFile,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        ) {
                            Icon(HugeIcons.FileImport, null, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.distill_furnace_read_file), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        placeholder = { Text(stringResource(R.string.distill_furnace_custom_text_hint)) },
                        minLines = 5,
                        maxLines = 10,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false),
                    )
                    // Target picker for direct add
                    Box {
                        val label = directTargetIdx?.let { targets.getOrNull(it) }
                            ?.let { resolveFurnaceTargetLabel(it, context) }
                            ?: stringResource(R.string.distill_furnace_unassigned)
                        Surface(
                            onClick = { targetMenuOpen = true },
                            shape = MaterialTheme.shapes.extraSmall,
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            border = BorderStroke(0.65.dp, MaterialTheme.colorScheme.outlineVariant),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = "${stringResource(R.string.distill_furnace_target_block)}：$label",
                                    style = MaterialTheme.typography.labelMedium,
                                )
                                Icon(HugeIcons.ArrowDown01, null, modifier = Modifier.size(13.dp))
                            }
                        }
                        DropdownMenu(
                            expanded = targetMenuOpen,
                            onDismissRequest = { targetMenuOpen = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.distill_furnace_unassigned)) },
                                onClick = {
                                    targetMenuOpen = false
                                    directTargetIdx = null
                                },
                            )
                            targets.forEachIndexed { idx, t ->
                                DropdownMenuItem(
                                    text = { Text(resolveFurnaceTargetLabel(t, context)) },
                                    onClick = {
                                        targetMenuOpen = false
                                        directTargetIdx = idx
                                    },
                                )
                            }
                        }
                    }

                    val hasText = text.isNotBlank()
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().padding(bottom = AppSpacing.xs),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        OutlinedButton(
                            onClick = {
                                manualSegments.clear()
                                manualSegments.addAll(splitParagraphsForManual(text))
                                manualMode = true
                            },
                            enabled = hasText,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            Text(stringResource(R.string.distill_furnace_manual_split), style = MaterialTheme.typography.labelMedium)
                        }
                        OutlinedButton(
                            onClick = {
                                onRequestAiSplit(title.trim(), text)
                            },
                            enabled = hasText,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            Icon(HugeIcons.Sparkles, null, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.distill_furnace_ai_split), style = MaterialTheme.typography.labelMedium)
                        }
                        Button(
                            onClick = {
                                val target = directTargetIdx?.let { targets.getOrNull(it) }
                                onConfirmParts(
                                    title.trim(),
                                    listOf(
                                        DistillFurnaceInputPart(
                                            title = target?.title.orEmpty(),
                                            key = target?.key,
                                            text = text.trim(),
                                        ),
                                    ),
                                )
                                onDismiss()
                            },
                            enabled = hasText,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Text(stringResource(R.string.distill_furnace_add_direct), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                } else {
                    Text(
                        text = stringResource(R.string.distill_furnace_manual_split_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Column(
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        manualSegments.forEachIndexed { idx, seg ->
                            var segMenu by remember(idx, seg.text.hashCode()) { mutableStateOf(false) }
                            val segTargetLabel = seg.targetIndex?.let { targets.getOrNull(it) }
                                ?.let { resolveFurnaceTargetLabel(it, context) }
                                ?: stringResource(R.string.distill_furnace_unassigned)
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                    verticalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Box {
                                            Surface(
                                                onClick = { segMenu = true },
                                                shape = MaterialTheme.shapes.extraSmall,
                                                color = MaterialTheme.colorScheme.surface,
                                                border = BorderStroke(0.65.dp, MaterialTheme.colorScheme.outlineVariant),
                                            ) {
                                                Row(
                                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                                                ) {
                                                    Text(segTargetLabel, style = MaterialTheme.typography.labelSmall)
                                                    Icon(HugeIcons.ArrowDown01, null, modifier = Modifier.size(12.dp))
                                                }
                                            }
                                            DropdownMenu(
                                                expanded = segMenu,
                                                onDismissRequest = { segMenu = false },
                                            ) {
                                                DropdownMenuItem(
                                                    text = { Text(stringResource(R.string.distill_furnace_unassigned)) },
                                                    onClick = {
                                                        segMenu = false
                                                        manualSegments[idx] = seg.copy(targetIndex = null)
                                                    },
                                                )
                                                targets.forEachIndexed { tIdx, target ->
                                                    DropdownMenuItem(
                                                        text = { Text(resolveFurnaceTargetLabel(target, context)) },
                                                        onClick = {
                                                            segMenu = false
                                                            manualSegments[idx] = seg.copy(targetIndex = tIdx)
                                                        },
                                                    )
                                                }
                                            }
                                        }
                                        Spacer(Modifier.weight(1f))
                                        if (idx > 0) {
                                            TextButton(
                                                onClick = {
                                                    val prev = manualSegments[idx - 1]
                                                    manualSegments[idx - 1] = prev.copy(text = "${prev.text}\n\n${seg.text}")
                                                    manualSegments.removeAt(idx)
                                                },
                                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                                modifier = Modifier.height(24.dp),
                                            ) {
                                                Text(stringResource(R.string.distill_furnace_merge_prev), style = MaterialTheme.typography.labelSmall)
                                            }
                                        }
                                        if (seg.text.contains('\n')) {
                                            TextButton(
                                                onClick = {
                                                    val lines = seg.text.lines()
                                                    val mid = (lines.size / 2).coerceAtLeast(1)
                                                    val first = lines.take(mid).joinToString("\n").trim()
                                                    val second = lines.drop(mid).joinToString("\n").trim()
                                                    if (first.isNotEmpty() && second.isNotEmpty()) {
                                                        manualSegments[idx] = seg.copy(text = first)
                                                        manualSegments.add(idx + 1, seg.copy(text = second))
                                                    }
                                                },
                                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                                modifier = Modifier.height(24.dp),
                                            ) {
                                                Text(stringResource(R.string.distill_furnace_split_here), style = MaterialTheme.typography.labelSmall)
                                            }
                                        }
                                    }
                                    Text(
                                        text = seg.text,
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 4,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(bottom = AppSpacing.xs),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(onClick = {
                            if (startInManualSplit) onDismiss() else manualMode = false
                        }) {
                            Text(stringResource(R.string.distill_cancel))
                        }
                        Spacer(Modifier.width(8.dp))
                        Button(
                            onClick = {
                                val parts = manualSegments
                                    .filter { it.text.isNotBlank() }
                                    .map { seg ->
                                        val target = seg.targetIndex?.let { targets.getOrNull(it) }
                                        DistillFurnaceInputPart(
                                            title = target?.title.orEmpty(),
                                            key = target?.key,
                                            text = seg.text.trim(),
                                        )
                                    }
                                if (parts.isNotEmpty()) {
                                    onConfirmParts(title.trim(), parts)
                                    onDismiss()
                                }
                            },
                            enabled = manualSegments.any { it.text.isNotBlank() },
                        ) {
                            Text(stringResource(R.string.distill_furnace_confirm_add))
                        }
                    }
                }
            }
        }
    }
}

private fun splitParagraphsForManual(raw: String): List<ManualSplitSegment> {
    val paragraphs = raw.trim()
        .split(Regex("""\r?\n\s*\r?\n+"""))
        .map { it.trim() }
        .filter { it.isNotEmpty() }
    val base = if (paragraphs.size > 1) paragraphs else raw.trim().lines().map { it.trim() }.filter { it.isNotEmpty() }
    return base.map { ManualSplitSegment(text = it, targetIndex = null) }
}

@Composable
internal fun CompactInlineTag(
    text: String,
    containerColor: Color,
    contentColor: Color,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = MaterialTheme.shapes.extraSmall,
        color = containerColor,
        contentColor = contentColor,
        modifier = modifier,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
        )
    }
}
