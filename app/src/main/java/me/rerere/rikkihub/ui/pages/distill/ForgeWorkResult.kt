package me.rerere.rikkihub.ui.pages.distill

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillFormatRenderer
import me.rerere.rikkihub.data.distill.ForgeCommand
import me.rerere.rikkihub.data.distill.ForgeDraft
import me.rerere.rikkihub.data.distill.ForgeItem
import me.rerere.rikkihub.data.distill.ForgePatch
import me.rerere.rikkihub.data.distill.ForgePresentation
import me.rerere.rikkihub.data.distill.ForgeRevision
import me.rerere.rikkihub.data.distill.ForgeStep
import me.rerere.rikkihub.data.distill.ForgeStyle
import me.rerere.rikkihub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.LocalAmoledStrong
import me.rerere.rikkihub.ui.theme.LocalDarkMode
import me.rerere.rikkihub.ui.theme.LocalDesign

// ---- Shared frameless primitives for method workspaces and the result panel ----

@Composable
internal fun forgePickTint(): Color {
    val colors = MaterialTheme.colorScheme
    val dark = LocalDarkMode.current
    return lerp(colors.surface, colors.primary, if (dark) 0.13f else 0.08f)
}

@Composable
internal fun forgeSelectedChipBg(): Color {
    val colors = MaterialTheme.colorScheme
    val dark = LocalDarkMode.current
    return if (dark) {
        lerp(colors.surfaceContainerLow, colors.primaryContainer, 0.65f)
    } else {
        lerp(colors.primaryContainer, colors.primary, 0.08f)
    }
}

@Composable
internal fun forgeSelectedChipInk(): Color {
    val colors = MaterialTheme.colorScheme
    val dark = LocalDarkMode.current
    return if (dark) colors.onSurface else lerp(colors.primary, colors.onSurface, 0.35f)
}

@Composable
internal fun ForgeGroupHeader(
    title: String,
    subtitle: String? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 8.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = title,
            fontSize = 14.5.sp,
            lineHeight = 19.sp,
            fontWeight = FontWeight.SemiBold,
            color = colors.onSurface,
            modifier = Modifier.weight(1f),
        )
        if (!subtitle.isNullOrBlank()) {
            Text(
                text = subtitle,
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (!actionLabel.isNullOrBlank() && onAction != null) {
            Text(
                text = actionLabel,
                fontSize = 13.sp,
                lineHeight = 18.sp,
                fontWeight = FontWeight.Medium,
                color = colors.primary,
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .clickable(role = Role.Button, onClick = onAction)
                    .padding(horizontal = 4.dp, vertical = 4.dp),
            )
        }
    }
}

@Composable
internal fun ForgeSegmentedControl(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val corner = LocalDesign.current.corner
    val selBg = forgeSelectedChipBg()
    val selInk = forgeSelectedChipInk()
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(34.dp)
            .clip(RoundedCornerShape(corner))
            .background(colors.surfaceContainerHigh)
            .padding(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        options.forEachIndexed { idx, label ->
            val selected = idx == selectedIndex
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(30.dp)
                    .clip(RoundedCornerShape((corner - 2.dp).coerceAtLeast(4.dp)))
                    .then(if (selected) Modifier.background(selBg) else Modifier)
                    .clickable(role = Role.Tab) { onSelect(idx) }
                    .padding(horizontal = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    fontWeight = FontWeight.Medium,
                    color = if (selected) selInk else colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
internal fun ForgeCleanChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val corner = LocalDesign.current.corner
    val bg = if (selected) forgeSelectedChipBg() else colors.surfaceContainerHigh
    val ink = if (selected) forgeSelectedChipInk() else colors.onSurface
    Box(
        modifier = modifier
            .heightIn(min = 32.dp)
            .clip(RoundedCornerShape(corner))
            .background(bg)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = 13.sp,
            lineHeight = 18.sp,
            fontWeight = FontWeight.Medium,
            color = ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun ForgeSettingRow(
    title: String,
    value: String? = null,
    subtitle: String? = null,
    showTopDivider: Boolean = true,
    showChevron: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Column(modifier = modifier.fillMaxWidth()) {
        if (showTopDivider) {
            HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant)
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = if (subtitle != null) 54.dp else 42.dp)
                .clickable(role = Role.Button, onClick = onClick)
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (!value.isNullOrBlank()) {
                Text(
                    text = value,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (showChevron) {
                Icon(
                    imageVector = HugeIcons.ArrowRight01,
                    contentDescription = null,
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(15.dp),
                )
            }
        }
    }
}

@Composable
internal fun ForgeInputSummaryRow(
    text: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 42.dp)
                .clickable(role = Role.Button, onClick = onToggle)
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = text,
                fontSize = 13.sp,
                lineHeight = 18.sp,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = stringResource(
                    if (expanded) R.string.forge_work_collapse else R.string.forge_edit_summary_edit,
                ),
                fontSize = 13.sp,
                lineHeight = 18.sp,
                fontWeight = FontWeight.Medium,
                color = colors.primary,
            )
        }
        HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ForgeFilledTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    singleLine: Boolean = false,
    minLines: Int = if (singleLine) 1 else 3,
    maxLines: Int = if (singleLine) 1 else 8,
    focusRequester: FocusRequester? = null,
    bringIntoViewRequester: BringIntoViewRequester? = null,
) {
    val colors = MaterialTheme.colorScheme
    val corner = LocalDesign.current.corner
    val shape = RoundedCornerShape(corner)
    val amoledStrong = LocalAmoledStrong.current
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    val localBring = bringIntoViewRequester ?: remember { BringIntoViewRequester() }

    LaunchedEffect(focused) {
        if (focused) {
            localBring.bringIntoView()
        }
    }

    val borderMod = when {
        focused -> Modifier.border(1.5.dp, colors.primary, shape)
        amoledStrong -> Modifier.border(1.dp, colors.outlineVariant, shape)
        else -> Modifier
    }
    val textStyle = TextStyle(
        fontSize = 15.sp,
        lineHeight = 22.sp,
        color = colors.onSurface,
    )

    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = singleLine,
        minLines = minLines,
        maxLines = maxLines,
        textStyle = textStyle,
        cursorBrush = SolidColor(colors.primary),
        interactionSource = interactionSource,
        modifier = modifier
            .fillMaxWidth()
            .bringIntoViewRequester(localBring)
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            .clip(shape)
            .background(if (amoledStrong) Color.Black else colors.surfaceContainerHigh)
            .then(borderMod)
            .heightIn(min = if (singleLine) 40.dp else 72.dp, max = if (singleLine) 56.dp else 200.dp)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        decorationBox = { innerTextField ->
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = if (singleLine) Alignment.CenterStart else Alignment.TopStart,
            ) {
                if (value.isEmpty()) {
                    Text(
                        text = placeholder,
                        style = textStyle.copy(color = colors.onSurfaceVariant.copy(alpha = 0.85f)),
                    )
                }
                innerTextField()
            }
        },
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ForgeFilledValueField(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    minLines: Int = 2,
    maxLines: Int = 6,
    focusRequester: FocusRequester? = null,
    bringIntoViewRequester: BringIntoViewRequester? = null,
) {
    val colors = MaterialTheme.colorScheme
    val corner = LocalDesign.current.corner
    val shape = RoundedCornerShape(corner)
    val amoledStrong = LocalAmoledStrong.current
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    val localBring = bringIntoViewRequester ?: remember { BringIntoViewRequester() }

    LaunchedEffect(focused) {
        if (focused) {
            localBring.bringIntoView()
        }
    }

    val borderMod = when {
        focused -> Modifier.border(1.5.dp, colors.primary, shape)
        amoledStrong -> Modifier.border(1.dp, colors.outlineVariant, shape)
        else -> Modifier
    }
    val textStyle = TextStyle(
        fontSize = 15.sp,
        lineHeight = 22.sp,
        color = colors.onSurface,
    )

    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        minLines = minLines,
        maxLines = maxLines,
        textStyle = textStyle,
        cursorBrush = SolidColor(colors.primary),
        interactionSource = interactionSource,
        modifier = modifier
            .fillMaxWidth()
            .bringIntoViewRequester(localBring)
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            .clip(shape)
            .background(if (amoledStrong) Color.Black else colors.surfaceContainerHigh)
            .then(borderMod)
            .heightIn(min = 72.dp, max = 200.dp)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        decorationBox = { innerTextField ->
            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.TopStart) {
                if (value.text.isEmpty()) {
                    Text(
                        text = placeholder,
                        style = textStyle.copy(color = colors.onSurfaceVariant.copy(alpha = 0.85f)),
                    )
                }
                innerTextField()
            }
        },
    )
}

@Composable
internal fun ForgeCheckRow(
    checked: Boolean,
    onToggle: () -> Unit,
    showTopDivider: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val boxShape = RoundedCornerShape(5.dp)
    Column(modifier = modifier.fillMaxWidth()) {
        if (showTopDivider) {
            HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant)
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(role = Role.Checkbox, onClick = onToggle)
                .padding(vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Box(
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(20.dp)
                    .clip(boxShape)
                    .then(
                        if (checked) {
                            Modifier.background(colors.primary)
                        } else {
                            Modifier.border(1.6.dp, colors.onSurfaceVariant, boxShape)
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (checked) {
                    Icon(
                        imageVector = HugeIcons.Tick01,
                        contentDescription = null,
                        tint = colors.onPrimary,
                        modifier = Modifier.size(13.dp),
                    )
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                content = content,
            )
        }
    }
}

@Composable
internal fun ForgeSelectionBlockSurface(
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val pickBg = forgePickTint()
    val barColor = if (selected) colors.primary else Color.Transparent
    val corner = LocalDesign.current.corner
    val shape = RoundedCornerShape(topEnd = corner, bottomEnd = corner)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .then(if (selected) Modifier.background(pickBg) else Modifier)
            .drawBehind {
                if (selected) {
                    drawRect(
                        color = barColor,
                        topLeft = Offset.Zero,
                        size = Size(3.dp.toPx(), size.height),
                    )
                }
            }
            .clickable(onClick = onClick)
            .padding(start = 11.dp, end = 8.dp, top = 11.dp, bottom = 11.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        content = content,
    )
}

// ---- Whitelisted Details, Warnings & Error Presentation ----

private val PRESENTATION_ENUM_KEYS = setOf(
    "cause",
    "status",
    "violation",
    "escalated",
    "locked",
    "hasLockedTarget",
)

private val PRESENTATION_COUNT_KEYS = setOf(
    "matchedTasks",
    "completedTasks",
)

@Composable
internal fun ForgeWhitelistedDetailsBlock(
    method: String,
    stepKind: String,
    item: ForgeItem,
    modifier: Modifier = Modifier,
) {
    val allowed = remember(method, stepKind, item.kind) {
        ForgePresentation.allowedKeys(method, stepKind, item.kind)
    }
    if (allowed.isEmpty() || item.details.isEmpty()) return

    val rows = buildList<Pair<String, String>> {
        for (key in allowed) {
            val raw = item.details[key]?.trim().orEmpty()
            if (raw.isEmpty()) continue
            val labelRes = ForgePresentation.keyRes(key) ?: continue
            val label = stringResource(labelRes)
            val displayValue = when {
                key in PRESENTATION_ENUM_KEYS -> {
                    val valueRes = ForgePresentation.valueRes(key, raw) ?: continue
                    stringResource(valueRes)
                }
                key in PRESENTATION_COUNT_KEYS -> {
                    val n = raw.toIntOrNull()?.takeIf { it >= 0 } ?: continue
                    n.toString()
                }
                else -> raw
            }
            add(label to displayValue)
        }
    }
    if (rows.isEmpty()) return

    val colors = MaterialTheme.colorScheme
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        rows.forEach { (label, value) ->
            Text(
                text = "$label：$value",
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
                color = colors.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun ForgeStepErrorBox(
    step: ForgeStep,
    modifier: Modifier = Modifier,
) {
    val pres = remember(step.errorCode, step.errorHttpStatus, step.canRetryNonStream) {
        ForgePresentation.errorPresentation(
            code = step.errorCode,
            httpStatus = step.errorHttpStatus,
            canRetryNonStream = step.canRetryNonStream,
        )
    }
    var expanded by remember(step.id) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val corner = LocalDesign.current.corner

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(corner))
            .background(colors.surfaceContainerLow)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(colors.error),
            )
            Text(
                text = stringResource(pres.titleRes),
                fontSize = 13.5.sp,
                lineHeight = 20.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = stringResource(
                    if (expanded) R.string.forge_edit_step_collapse_why else R.string.forge_edit_step_why,
                ),
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = colors.primary,
            )
        }
        if (expanded) {
            Text(
                text = stringResource(pres.reasonRes),
                fontSize = 13.sp,
                lineHeight = 20.sp,
                color = colors.onSurfaceVariant,
            )
            Text(
                text = stringResource(pres.actionRes),
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
                fontWeight = FontWeight.Medium,
                color = colors.primary,
            )
        }
    }
}

@Composable
internal fun ForgeStepWarningsNotice(
    step: ForgeStep,
    modifier: Modifier = Modifier,
) {
    // Running or queued attempts never show terminal partial/warning notices.
    if (step.status in setOf("queued", "running")) return
    val output = step.output ?: return
    val assessment = remember(step) { step.effectiveAssessment() }
    val missingCount = assessment.missingBlockIds.size
    val unchangedCount = assessment.unchangedItemIds.size
    val hasTruncated = step.total > 0 && step.end > 0 && step.end < step.total
    val rawWarnings = output.warnings
    if (missingCount == 0 && unchangedCount == 0 && !hasTruncated && rawWarnings.isEmpty() && !assessment.incomplete) {
        return
    }

    val colors = MaterialTheme.colorScheme
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (missingCount > 0) {
            Text(
                text = stringResource(R.string.forge_edit_result_missing_blocks, missingCount),
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
                color = colors.onSurfaceVariant,
            )
        } else if (assessment.incomplete && step.status == "partial") {
            Text(
                text = stringResource(R.string.forge_work_partial_notice),
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
                color = colors.onSurfaceVariant,
            )
        }
        if (unchangedCount > 0) {
            Text(
                text = stringResource(R.string.forge_edit_result_unchanged_count, unchangedCount),
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
                color = colors.onSurfaceVariant,
            )
        }
        if (hasTruncated) {
            Text(
                text = stringResource(R.string.forge_work_truncated_notice, step.end, step.total),
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = colors.onSurfaceVariant,
            )
        }
        if (rawWarnings.isNotEmpty()) {
            val localizedWarnings = rawWarnings
                .map { stringResource(ForgePresentation.warningRes(it)) }
                .distinct()
            var open by remember(step.id) { mutableStateOf(false) }
            Text(
                text = stringResource(R.string.forge_work_warnings_title, localizedWarnings.size),
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
                fontWeight = FontWeight.Medium,
                color = colors.primary,
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .clickable { open = !open }
                    .padding(vertical = 2.dp),
            )
            if (open) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    localizedWarnings.forEach { msg ->
                        Text(
                            text = "· $msg",
                            fontSize = 12.5.sp,
                            lineHeight = 18.sp,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

// ---- Terminal step filtering helpers ----

internal fun List<ForgeStep>.latestAttemptOfKinds(kinds: Set<String>): ForgeStep? =
    filter { it.kind in kinds }
        .maxWithOrNull(compareBy<ForgeStep> { it.seq }.thenBy { it.attempt })

internal fun List<ForgeStep>.terminalStyleResults(): List<ForgeStep> = resultStyleSteps()

internal fun List<ForgeStep>.resolveTerminalResult(draft: ForgeDraft): ForgeStep? {
    val structured = terminalStyleResults()
    if (structured.isNotEmpty()) {
        val selected = draft.resultId?.let { id -> structured.lastOrNull { it.id == id } }
        return selected ?: structured.lastOrNull()
    }
    return resolveRawOnlyResult(draft)
}

internal fun buildInlinePatchDiffAnnotated(
    before: String,
    after: String,
    applied: Boolean,
    delColor: Color,
    insColor: Color,
    insBg: Color,
    normalColor: Color,
): AnnotatedString = buildAnnotatedString {
    if (!applied) {
        withStyle(SpanStyle(color = normalColor)) { append(before) }
    } else {
        if (before.isNotEmpty()) {
            withStyle(
                SpanStyle(
                    color = delColor,
                    textDecoration = TextDecoration.LineThrough,
                ),
            ) {
                append(before)
            }
        }
        if (after.isNotEmpty()) {
            if (before.isNotEmpty()) append(" ")
            withStyle(SpanStyle(color = insColor, background = insBg)) {
                append(after)
            }
        }
    }
}

private fun buildBlockInlineDiff(
    originalText: String,
    patches: List<ForgePatch>,
    delColor: Color,
    insColor: Color,
    insBg: Color,
    normalColor: Color,
): AnnotatedString {
    val valid = patches
        .filter { it.start in 0..originalText.length && it.end in it.start..originalText.length }
        .sortedWith(compareBy<ForgePatch> { it.start }.thenBy { it.end })
    val nonOverlapping = mutableListOf<ForgePatch>()
    var lastEnd = -1
    for (p in valid) {
        if (p.start >= lastEnd) {
            nonOverlapping.add(p)
            lastEnd = p.end
        }
    }
    return buildAnnotatedString {
        var cursor = 0
        for (p in nonOverlapping) {
            if (p.start > cursor) {
                withStyle(SpanStyle(color = normalColor)) {
                    append(originalText, cursor, p.start)
                }
            }
            if (p.end > p.start) {
                withStyle(
                    SpanStyle(
                        color = delColor,
                        textDecoration = TextDecoration.LineThrough,
                    ),
                ) {
                    append(originalText, p.start, p.end)
                }
            }
            if (p.after.isNotEmpty()) {
                withStyle(SpanStyle(color = insColor, background = insBg)) {
                    append(p.after)
                }
            }
            cursor = p.end
        }
        if (cursor < originalText.length) {
            withStyle(SpanStyle(color = normalColor)) {
                append(originalText, cursor, originalText.length)
            }
        }
    }
}

private fun truncateVisibleCodePoints(text: String, maxChars: Int): String {
    if (text.isEmpty() || maxChars <= 0) return ""
    val count = text.codePointCount(0, text.length)
    if (count <= maxChars) return text
    val endIdx = text.offsetByCodePoints(0, maxChars)
    return text.substring(0, endIdx)
}

@Composable
private fun localizedMethodLabel(method: String): String = when (method) {
    "condense" -> stringResource(R.string.forge_edit_result_method_condense)
    "generalize" -> stringResource(R.string.forge_edit_result_method_generalize)
    "branch" -> stringResource(R.string.forge_edit_result_method_branch)
    "feedback" -> stringResource(R.string.forge_edit_result_method_feedback)
    "blend" -> stringResource(R.string.forge_edit_result_method_blend)
    "temper" -> stringResource(R.string.forge_edit_result_method_temper)
    else -> stringResource(R.string.forge_edit_result_method_heart)
}

@Composable
private fun resolveResultDisplayName(
    method: String,
    draft: ForgeDraft,
    step: ForgeStep,
    stepWork: WorkCopy,
): String {
    val userCustom = stepWork.saveName?.trim()
    if (!userCustom.isNullOrEmpty()) return userCustom

    val primarySourceName = draft.sources
        .firstOrNull { it.kind == "style" }
        ?.name
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: step.original?.name?.trim()?.takeIf { it.isNotEmpty() }

    val suggested = step.output?.suggestedName
        ?.lineSequence()
        ?.firstOrNull { it.isNotBlank() }
        ?.trim()
        ?.let { truncateVisibleCodePoints(it, 12) }
        ?.takeIf { it.isNotEmpty() && it != primarySourceName }
    if (suggested != null) return suggested

    if (primarySourceName != null) {
        return stringResource(
            R.string.forge_edit_result_fallback_name,
            primarySourceName,
            localizedMethodLabel(method),
        )
    }
    if (method == "heart") {
        return stringResource(R.string.forge_edit_result_fallback_heart)
    }
    return step.output?.style?.name?.trim()?.takeIf { it.isNotEmpty() }
        ?: stringResource(R.string.forge_work_result_title)
}

// ---- Public/internal diff & render helpers ----

internal data class ForgeBlockDiffEntry(
    val blockId: String,
    val title: String,
    val before: String?,
    val after: String,
    val status: String, // "added" | "changed" | "unchanged"
)

internal fun computeForgeBlockDiffs(
    original: ForgeStyle?,
    candidate: ForgeStyle,
): List<ForgeBlockDiffEntry> {
    if (original == null) {
        return candidate.blocks.map { block ->
            ForgeBlockDiffEntry(
                blockId = block.id,
                title = block.title.ifBlank { block.key.orEmpty() },
                before = null,
                after = block.content,
                status = "added",
            )
        }
    }
    val byId = original.blocks.associateBy { it.id }
    val byKey = original.blocks.filter { !it.key.isNullOrBlank() }.associateBy { it.key!! }
    return candidate.blocks.map { block ->
        val prev = byId[block.id] ?: block.key?.let { byKey[it] }
        val status = when {
            prev == null -> "added"
            prev.content.trim() == block.content.trim() -> "unchanged"
            else -> "changed"
        }
        ForgeBlockDiffEntry(
            blockId = block.id,
            title = block.title.ifBlank { block.key.orEmpty() },
            before = prev?.content,
            after = block.content,
            status = status,
        )
    }
}

internal fun renderForgeStyleText(style: ForgeStyle): String {
    if (style.rendered.isNotBlank()) return style.rendered
    return DistillFormatRenderer.renderAssistantPreview(
        blocks = style.blocks.map { it.toFormatInput() },
        outputFormat = style.format,
    ).combinedText
}

// ---- ForgeResultSection ----

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ForgeResultSection(
    method: String,
    draft: ForgeDraft,
    onChange: (ForgeDraft) -> Unit,
    steps: List<ForgeStep>,
    busy: Boolean,
    onCommand: (String, ForgeCommand) -> Unit,
    onTrial: ((String) -> Unit)? = null,
    reportTabLabelRes: Int = R.string.forge_work_tab_report,
    trialTabLabelRes: Int = R.string.forge_work_tab_trial,
    @Suppress("UNUSED_PARAMETER") saveButtonLabelRes: Int = R.string.forge_work_save_style_btn,
    extraReportContent: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
    ui: ForgeWorkUi,
) {
    val structuredResults = remember(steps) { steps.terminalStyleResults() }
    val activeStructured = remember(structuredResults, draft.resultId) {
        if (structuredResults.isEmpty()) null
        else draft.resultId?.let { id -> structuredResults.lastOrNull { it.id == id } }
            ?: structuredResults.lastOrNull()
    }
    val rawOnlyStep = remember(steps, draft.resultId, activeStructured) {
        if (activeStructured != null) null else steps.resolveRawOnlyResult(draft)
    }
    val emptyTerminalStep = remember(steps, activeStructured, rawOnlyStep) {
        if (activeStructured != null || rawOnlyStep != null) {
            null
        } else {
            steps.lastOrNull {
                it.status in setOf("done", "partial") &&
                    it.kind in setOf("compose", "revise", "revise_and_retest") &&
                    it.output != null &&
                    it.output.text.isBlank()
            }
        }
    }
    val activeStep = activeStructured ?: rawOnlyStep ?: emptyTerminalStep ?: return

    val context = LocalContext.current
    val toaster = LocalToaster.current
    val colors = MaterialTheme.colorScheme
    val stepWork = ui.workFor(activeStep.id)
    val assessment = remember(activeStep) { activeStep.effectiveAssessment() }
    val baseStyle = activeStructured?.output?.style

    // Hydrate authoritative projection when entering a saveable structured step.
    LaunchedEffect(activeStep.id, assessment.canSave) {
        if (baseStyle != null && assessment.canSave) {
            ui.requestProjection(activeStep.id)
        }
    }

    // Pre-hand-edit selection baseline used for editBases and conflict comparison.
    val selectionBaseStyle = remember(activeStep, stepWork.selectedIds, stepWork.originalFormat, method) {
        val selected = stepWork.selectedIds
        val original = activeStep.original
        val items = activeStep.output?.items.orEmpty()
        if (selected != null && original != null && activeStep.kind == "revise" &&
            method in setOf("condense", "generalize")
        ) {
            runCatching { ForgeRevision.apply(original, items, selected, stepWork.originalFormat) }
                .getOrNull() ?: baseStyle
        } else {
            baseStyle
        }
    }

    val projectionMatchesStep = remember(ui.projection, baseStyle) {
        ui.projection != null && baseStyle != null &&
            ui.projection.style.blocks.map { it.id } == baseStyle.blocks.map { it.id }
    }
    val projectedStyle = when {
        baseStyle == null -> null
        projectionMatchesStep -> ui.projection!!.style
        else -> selectionBaseStyle ?: baseStyle
    }

    // Apply live local edits optimistically for zero-lag display while projection catches up.
    val effectiveStyle = remember(projectedStyle, stepWork.editsByBlock) {
        val src = projectedStyle ?: return@remember null
        if (stepWork.editsByBlock.isEmpty()) return@remember src
        val blocks = src.blocks.map { block ->
            val edited = stepWork.editsByBlock[block.id]
            if (edited != null) block.copy(content = edited) else block
        }
        src.copy(
            blocks = blocks,
            rendered = DistillFormatRenderer.renderAssistantPreview(
                blocks = blocks.map { it.toFormatInput() },
                outputFormat = src.format,
            ).combinedText,
        )
    }

    val displayName = resolveResultDisplayName(method, draft, activeStep, stepWork)
    val activeTab = stepWork.activeTab.coerceIn(0, 2)
    var renameSheetOpen by remember(activeStep.id) { mutableStateOf(false) }

    LaunchedEffect(ui.missingTarget, activeStep.id) {
        val target = ui.missingTarget ?: return@LaunchedEffect
        if (target.sectionId == "tasks" && stepWork.activeTab != 2) {
            // Switch to Trial tab; mounted ForgeTaskSection(ui = ui) will expand, scroll, and consume target.
            ui.updateWork(activeStep.id) { it.copy(activeTab = 2) }
        }
    }

    val trialSteps = remember(steps) {
        steps.filter { it.kind in setOf("write", "write_original", "rewrite") }
    }
    val maxBaseRevision = remember(steps) { steps.maxOfOrNull { it.baseRevision } ?: 0L }
    val primaryStyleId = draft.sources.firstOrNull { it.kind == "style" }?.styleId?.takeIf { it.isNotBlank() }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Result header: serif title + Rename link (matches app.js result())
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = displayName,
                fontSize = 16.sp,
                lineHeight = 22.sp,
                fontFamily = FontFamily.Serif,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (activeStep.baseRevision < maxBaseRevision) {
                Text(
                    text = stringResource(R.string.forge_work_based_on_earlier),
                    fontSize = 12.sp,
                    color = colors.onSurfaceVariant,
                )
            }
            if (activeStep.status in setOf("partial", "failed", "unconfirmed", "stopped")) {
                ForgeStatusBadge(status = activeStep.status)
            }
            Text(
                text = stringResource(R.string.forge_edit_result_rename),
                fontSize = 13.sp,
                lineHeight = 18.sp,
                fontWeight = FontWeight.Medium,
                color = colors.primary,
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .clickable(role = Role.Button) { renameSheetOpen = true }
                    .padding(horizontal = 4.dp, vertical = 4.dp),
            )
        }

        if (structuredResults.size > 1) {
            ForgeStepSelectorBar(
                steps = structuredResults,
                selectedStepId = activeStep.id,
                onSelect = { id ->
                    onChange(draft.copy(resultId = id))
                    ui.onAnchor(ForgeAnchor(sectionId = "result"))
                },
                labelRes = R.string.forge_work_result_label,
            )
        }

        ForgeStepWarningsNotice(step = activeStep)

        if (activeStep.kind == "edit" && trialSteps.any { it.seq < activeStep.seq }) {
            Text(
                text = stringResource(R.string.forge_work_edited_stale_trial),
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
                color = colors.onSurfaceVariant,
            )
        }

        // Empty terminal output
        if (effectiveStyle == null && activeStep.output?.text.isNullOrBlank()) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.forge_edit_result_empty_output),
                    fontSize = 14.sp,
                    lineHeight = 21.sp,
                    color = colors.onSurfaceVariant,
                )
                Text(
                    text = stringResource(R.string.forge_edit_result_create_blank),
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = colors.primary,
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .clickable(enabled = !busy) {
                            onCommand("copy-draft", forgeCmd(stepId = activeStep.id, name = displayName))
                        }
                        .padding(vertical = 6.dp),
                )
            }
        } else if (effectiveStyle == null) {
            // Case 2: Raw text only
            ForgeRawOnlyResultBody(
                activeStep = activeStep,
                stepWork = stepWork,
                ui = ui,
                onCopy = { text ->
                    copyTextToClipboard(context, text)
                    toaster.show(context.getString(R.string.forge_work_copied), ToastType.Success)
                },
            )
        } else {
            // Case 3: Structured style result
            val tabs = listOf(
                stringResource(R.string.forge_work_tab_draft),
                stringResource(reportTabLabelRes),
                stringResource(trialTabLabelRes),
            )
            ForgeSegmentedControl(
                options = tabs,
                selectedIndex = activeTab,
                onSelect = { idx ->
                    ui.updateWork(activeStep.id) { it.copy(activeTab = idx) }
                    ui.onAnchor(ForgeAnchor(sectionId = "result"))
                },
            )

            when (activeTab) {
                0 -> {
                    ForgeCandidateDraftTab(
                        method = method,
                        activeStep = activeStep,
                        selectionBase = selectionBaseStyle ?: effectiveStyle,
                        effectiveStyle = effectiveStyle,
                        missingBlockIds = assessment.missingBlockIds.toSet(),
                        stepWork = stepWork,
                        ui = ui,
                        onCopyAll = {
                            copyTextToClipboard(context, renderForgeStyleText(effectiveStyle))
                            toaster.show(context.getString(R.string.forge_work_copied), ToastType.Success)
                        },
                    )
                }

                1 -> {
                    ForgeCandidateReportTab(
                        method = method,
                        step = activeStep,
                        style = effectiveStyle,
                        extraReportContent = extraReportContent,
                    )
                }

                2 -> {
                    ForgeCandidateTrialTab(
                        draft = draft,
                        onChange = onChange,
                        activeStep = activeStep,
                        trialSteps = trialSteps,
                        styleIdForBank = primaryStyleId,
                        savedStyleId = stepWork.savedStyleId?.takeIf { it.isNotBlank() },
                        onTrial = onTrial,
                        busy = busy,
                        onCommand = onCommand,
                        ui = ui,
                    )
                }
            }
        }
    }

    if (renameSheetOpen) {
        ForgeRenameStyleSheet(
            initialName = displayName,
            onDismiss = { renameSheetOpen = false },
            onConfirm = { nextName ->
                val trimmed = nextName.trim()
                ui.updateWork(activeStep.id) {
                    it.copy(saveName = trimmed.ifEmpty { null })
                }
                renameSheetOpen = false
            },
        )
    }
}

@Composable
private fun ForgeRenameStyleSheet(
    initialName: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var text by remember(initialName) { mutableStateOf(initialName) }
    val colors = MaterialTheme.colorScheme
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.forge_edit_result_rename_title),
                fontSize = 16.sp,
                lineHeight = 22.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface,
            )
            ForgeFilledTextField(
                value = text,
                onValueChange = { text = it },
                placeholder = stringResource(R.string.forge_work_save_name_hint),
                singleLine = true,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.forge_work_cancel),
                    fontSize = 14.sp,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(onClick = onDismiss)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                )
                Button(
                    onClick = { onConfirm(text) },
                    enabled = text.isNotBlank(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Text(stringResource(R.string.forge_work_done))
                }
            }
        }
    }
}

@Composable
private fun ForgeRawOnlyResultBody(
    activeStep: ForgeStep,
    stepWork: WorkCopy,
    ui: ForgeWorkUi,
    onCopy: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val rawBaseline = activeStep.output?.text.orEmpty()
    val editedRaw = stepWork.editsByBlock["raw"] ?: rawBaseline

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = stringResource(R.string.forge_edit_result_raw_only_title),
            fontSize = 14.5.sp,
            lineHeight = 20.sp,
            fontWeight = FontWeight.SemiBold,
            color = colors.onSurface,
        )
        Text(
            text = stringResource(R.string.forge_edit_result_raw_only_hint),
            fontSize = 13.sp,
            lineHeight = 19.sp,
            color = colors.onSurfaceVariant,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = stringResource(R.string.forge_edit_result_raw_uncategorized),
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface,
            )
            Text(
                text = stringResource(R.string.forge_edit_result_copy_plain),
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = colors.primary,
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .clickable { onCopy(editedRaw) }
                    .padding(horizontal = 4.dp, vertical = 4.dp),
            )
        }
        ForgeFilledTextField(
            value = editedRaw,
            onValueChange = { next ->
                ui.updateWork(activeStep.id) { cur ->
                    cur.withBlockEdit("raw", rawBaseline, next)
                }
            },
            placeholder = stringResource(R.string.forge_edit_result_raw_uncategorized),
            minLines = 5,
            maxLines = 14,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
private fun ForgeCandidateDraftTab(
    method: String,
    activeStep: ForgeStep,
    selectionBase: ForgeStyle,
    effectiveStyle: ForgeStyle,
    missingBlockIds: Set<String>,
    stepWork: WorkCopy,
    ui: ForgeWorkUi,
    onCopyAll: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val pickBg = forgePickTint()
    var editingBlockId by remember(activeStep.id) { mutableStateOf<String?>(null) }
    var comparingConflictBlockId by remember(activeStep.id) { mutableStateOf<String?>(null) }

    val supportsInlineDiff = method == "condense" &&
        activeStep.kind == "revise" &&
        activeStep.original != null &&
        activeStep.output?.items?.any { it.kind == "group" } == true
    var showInlineDiff by remember(activeStep.id) { mutableStateOf(supportsInlineDiff) }

    val projectedBaseById = remember(selectionBase) {
        selectionBase.blocks.associateBy { it.id }
    }
    val originalById = remember(activeStep.original) {
        activeStep.original?.blocks?.associateBy { it.id }.orEmpty()
    }
    val selectedCondensePatchesByBlock = remember(activeStep, stepWork.selectedIds, supportsInlineDiff) {
        if (!supportsInlineDiff) {
            emptyMap()
        } else {
            val groups = activeStep.output?.items?.filter { it.kind == "group" }.orEmpty()
            val selected = stepWork.selectedIds ?: groups.map { it.id }.toSet()
            groups
                .filter { it.id in selected }
                .flatMap { it.patches }
                .groupBy { it.blockId }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // Lightweight utility bar: updating notice, inline diff toggle (Condense), copy, revert edits
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (ui.projecting) {
                Text(
                    text = stringResource(R.string.forge_edit_result_updating),
                    fontSize = 12.sp,
                    color = colors.onSurfaceVariant,
                )
            }
            Spacer(Modifier.weight(1f))
            if (supportsInlineDiff) {
                Text(
                    text = stringResource(
                        if (showInlineDiff) R.string.forge_edit_condense_only_draft
                        else R.string.forge_edit_condense_show_diff,
                    ),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = colors.primary,
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .clickable { showInlineDiff = !showInlineDiff }
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                )
            }
            if (stepWork.editsByBlock.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.forge_edit_result_reset_edits),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .clickable {
                            editingBlockId = null
                            comparingConflictBlockId = null
                            ui.updateWork(activeStep.id) { cur ->
                                cur.copy(
                                    editsByBlock = emptyMap(),
                                    editBases = emptyMap(),
                                    conflictBlockIds = emptySet(),
                                    savedStyleId = null,
                                    savedDigest = null,
                                )
                            }
                        }
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .clickable(onClick = onCopyAll)
                    .padding(horizontal = 4.dp, vertical = 4.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.Copy01,
                    contentDescription = null,
                    tint = colors.primary,
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    text = stringResource(R.string.forge_edit_result_copy_plain),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = colors.primary,
                )
            }
        }

        // Continuous frameless Markdown blocks; tap body or pencil to edit inline
        effectiveStyle.blocks.forEachIndexed { idx, block ->
            val blockBringIntoView = remember(block.id) { BringIntoViewRequester() }
            val hasConflict = block.id in stepWork.conflictBlockIds
            val isEditing = editingBlockId == block.id
            val isComparing = comparingConflictBlockId == block.id
            val baseContent = projectedBaseById[block.id]?.content ?: block.content
            val currentContent = stepWork.editsByBlock[block.id] ?: baseContent
            val isMissing = block.id in missingBlockIds || currentContent.isBlank()
            val blockTitle = block.title.ifBlank {
                block.key?.takeIf { it.isNotBlank() } ?: stringResource(R.string.forge_edit_unnamed_block)
            }

            LaunchedEffect(ui.missingTarget, block.id) {
                val target = ui.missingTarget
                if (target != null && target.sectionId == "result" && target.itemId == block.id) {
                    blockBringIntoView.bringIntoView()
                    ui.consumeTarget()
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .bringIntoViewRequester(blockBringIntoView)
                    .padding(top = if (idx == 0) 4.dp else 14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = blockTitle,
                        fontSize = 15.sp,
                        lineHeight = 21.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (block.enabled) colors.onSurface else colors.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    if (!block.enabled) {
                        Text(
                            text = stringResource(R.string.forge_work_disabled_block),
                            fontSize = 12.sp,
                            color = colors.onSurfaceVariant,
                        )
                    }
                    if (isEditing) {
                        Text(
                            text = stringResource(R.string.forge_edit_result_editing_done),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = colors.primary,
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .clickable { editingBlockId = null }
                                .padding(horizontal = 4.dp, vertical = 2.dp),
                        )
                    } else {
                        Icon(
                            imageVector = HugeIcons.PencilEdit01,
                            contentDescription = stringResource(R.string.forge_work_edit),
                            tint = colors.onSurfaceVariant,
                            modifier = Modifier
                                .size(16.dp)
                                .clickable {
                                    editingBlockId = block.id
                                    ui.onAnchor(ForgeAnchor(sectionId = "result", blockId = block.id))
                                },
                        )
                    }
                }

                // Overlap conflict resolution bar
                if (hasConflict) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(LocalDesign.current.corner))
                            .background(colors.surfaceContainerLow)
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.forge_edit_result_conflict_banner),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.onSurface,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            ForgeCleanChip(
                                label = stringResource(R.string.forge_edit_result_conflict_keep_edit),
                                selected = false,
                                onClick = {
                                    comparingConflictBlockId = null
                                    ui.updateWork(activeStep.id) { cur ->
                                        cur.copy(
                                            editBases = cur.editBases + (block.id to baseContent),
                                            conflictBlockIds = cur.conflictBlockIds - block.id,
                                            savedStyleId = null,
                                            savedDigest = null,
                                        )
                                    }
                                },
                            )
                            ForgeCleanChip(
                                label = stringResource(R.string.forge_edit_result_conflict_use_selection),
                                selected = false,
                                onClick = {
                                    comparingConflictBlockId = null
                                    editingBlockId = null
                                    ui.updateWork(activeStep.id) { cur ->
                                        cur.copy(
                                            editsByBlock = cur.editsByBlock - block.id,
                                            editBases = cur.editBases - block.id,
                                            conflictBlockIds = cur.conflictBlockIds - block.id,
                                            savedStyleId = null,
                                            savedDigest = null,
                                        )
                                    }
                                },
                            )
                            ForgeCleanChip(
                                label = stringResource(R.string.forge_edit_result_conflict_compare),
                                selected = isComparing,
                                onClick = {
                                    comparingConflictBlockId = if (isComparing) null else block.id
                                    if (!isComparing) editingBlockId = block.id
                                },
                            )
                        }
                        if (isComparing) {
                            HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant)
                            Text(
                                text = stringResource(R.string.forge_edit_result_conflict_from_selection),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.primary,
                            )
                            SelectionContainer {
                                Text(
                                    text = baseContent,
                                    fontSize = 13.5.sp,
                                    lineHeight = 20.sp,
                                    color = colors.onSurfaceVariant,
                                )
                            }
                            Text(
                                text = stringResource(R.string.forge_edit_result_conflict_your_edit),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.onSurface,
                            )
                            Text(
                                text = stringResource(R.string.forge_edit_result_conflict_confirm),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = colors.primary,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(4.dp))
                                    .clickable {
                                        comparingConflictBlockId = null
                                        ui.updateWork(activeStep.id) { cur ->
                                            cur.copy(
                                                editBases = if (block.id in cur.editsByBlock) {
                                                    cur.editBases + (block.id to baseContent)
                                                } else {
                                                    cur.editBases - block.id
                                                },
                                                conflictBlockIds = cur.conflictBlockIds - block.id,
                                                savedStyleId = null,
                                                savedDigest = null,
                                            )
                                        }
                                    }
                                    .padding(vertical = 4.dp),
                            )
                        }
                    }
                }

                if (isEditing) {
                    ForgeFilledTextField(
                        value = currentContent,
                        onValueChange = { next ->
                            ui.updateWork(activeStep.id) { cur ->
                                val updated = cur.withBlockEdit(block.id, baseContent, next)
                                if (isComparing) {
                                    updated.copy(conflictBlockIds = updated.conflictBlockIds + block.id)
                                } else {
                                    updated
                                }
                            }
                        },
                        placeholder = blockTitle,
                        minLines = 3,
                        maxLines = 14,
                    )
                } else if (isMissing) {
                    Text(
                        text = stringResource(R.string.forge_edit_result_missing_block_slot),
                        fontSize = 14.sp,
                        lineHeight = 21.sp,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(6.dp))
                            .background(colors.surfaceContainerLow)
                            .clickable {
                                editingBlockId = block.id
                                ui.onAnchor(ForgeAnchor(sectionId = "result", blockId = block.id))
                            }
                            .padding(horizontal = 10.dp, vertical = 10.dp),
                    )
                } else {
                    val blockPatches = selectedCondensePatchesByBlock[block.id].orEmpty()
                    val origBlock = originalById[block.id]
                    val canShowDiff = showInlineDiff &&
                        block.id !in stepWork.editsByBlock &&
                        origBlock != null &&
                        blockPatches.isNotEmpty()
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(4.dp))
                            .clickable {
                                editingBlockId = block.id
                                ui.onAnchor(ForgeAnchor(sectionId = "result", blockId = block.id))
                            }
                            .padding(vertical = 2.dp),
                    ) {
                        SelectionContainer {
                            if (canShowDiff) {
                                val annotated = buildBlockInlineDiff(
                                    originalText = origBlock!!.content,
                                    patches = blockPatches,
                                    delColor = colors.onSurfaceVariant.copy(alpha = 0.8f),
                                    insColor = colors.primary,
                                    insBg = pickBg,
                                    normalColor = if (block.enabled) colors.onSurface else colors.onSurfaceVariant,
                                )
                                Text(
                                    text = annotated,
                                    fontSize = 14.5.sp,
                                    lineHeight = 23.sp,
                                )
                            } else {
                                MarkdownBlock(
                                    content = currentContent,
                                    style = TextStyle(
                                        fontSize = 14.5.sp,
                                        lineHeight = 23.sp,
                                        color = if (block.enabled) colors.onSurface else colors.onSurfaceVariant,
                                    ),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ForgeCandidateReportTab(
    method: String,
    step: ForgeStep,
    style: ForgeStyle,
    extraReportContent: (@Composable () -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    val pickBg = forgePickTint()
    val diffs = remember(step.original, style) {
        if (step.original != null) computeForgeBlockDiffs(step.original, style) else emptyList()
    }
    val diffMap = remember(diffs) { diffs.associateBy { it.blockId } }
    val items = step.output?.items.orEmpty()

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        extraReportContent?.invoke()

        if (diffs.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ForgeGroupHeader(title = stringResource(R.string.forge_work_diff_section))
                SelectionContainer {
                    Column {
                        diffs.forEachIndexed { idx, diff ->
                            if (idx > 0) {
                                HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant)
                            }
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = diff.title.ifBlank { stringResource(R.string.forge_edit_unnamed_block) },
                                        fontSize = 15.sp,
                                        lineHeight = 21.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = colors.onSurface,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        text = when (diff.status) {
                                            "added" -> stringResource(R.string.forge_work_diff_added)
                                            "changed" -> stringResource(R.string.forge_work_diff_changed)
                                            else -> stringResource(R.string.forge_work_diff_unchanged)
                                        },
                                        fontSize = 12.sp,
                                        color = if (diff.status == "unchanged") colors.onSurfaceVariant else colors.primary,
                                    )
                                }
                                if (diff.status == "changed" && !diff.before.isNullOrBlank()) {
                                    Text(
                                        text = stringResource(R.string.forge_edit_diff_before),
                                        fontSize = 12.sp,
                                        color = colors.onSurfaceVariant,
                                    )
                                    Text(
                                        text = diff.before,
                                        fontSize = 14.sp,
                                        lineHeight = 22.sp,
                                        color = colors.onSurfaceVariant.copy(alpha = 0.85f),
                                        textDecoration = TextDecoration.LineThrough,
                                    )
                                    Text(
                                        text = stringResource(R.string.forge_edit_diff_after),
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = colors.primary,
                                    )
                                    Text(
                                        text = diff.after,
                                        fontSize = 14.5.sp,
                                        lineHeight = 23.sp,
                                        color = colors.primary,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(4.dp))
                                            .background(pickBg)
                                            .padding(horizontal = 6.dp, vertical = 4.dp),
                                    )
                                } else if (diff.status == "added") {
                                    MarkdownBlock(
                                        content = diff.after,
                                        style = TextStyle(
                                            fontSize = 14.5.sp,
                                            lineHeight = 23.sp,
                                            color = colors.onSurface,
                                        ),
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        if (items.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ForgeGroupHeader(title = stringResource(R.string.forge_work_rationale_section))
                SelectionContainer {
                    Column {
                        items.forEachIndexed { idx, item ->
                            if (idx > 0) {
                                HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant)
                            }
                            val claimedNoActualDiff = item.targets.isNotEmpty() &&
                                diffMap.isNotEmpty() &&
                                item.targets.all { tid -> diffMap[tid]?.status == "unchanged" }
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = item.title.ifBlank { stringResource(R.string.forge_edit_unnamed_block) },
                                        fontSize = 14.5.sp,
                                        lineHeight = 21.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = colors.onSurface,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (claimedNoActualDiff) {
                                        Text(
                                            text = stringResource(R.string.forge_work_diff_unchanged),
                                            fontSize = 12.sp,
                                            color = colors.onSurfaceVariant,
                                        )
                                    }
                                }
                                if (item.reason.isNotBlank()) {
                                    Text(
                                        text = item.reason,
                                        fontSize = 13.5.sp,
                                        lineHeight = 21.sp,
                                        color = colors.onSurfaceVariant,
                                    )
                                }
                                if (item.proposal.isNotBlank()) {
                                    Text(
                                        text = item.proposal,
                                        fontSize = 14.sp,
                                        lineHeight = 22.sp,
                                        color = colors.onSurface,
                                    )
                                }
                                ForgeWhitelistedDetailsBlock(
                                    method = method,
                                    stepKind = step.kind,
                                    item = item,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ForgeCandidateTrialTab(
    draft: ForgeDraft,
    onChange: (ForgeDraft) -> Unit,
    activeStep: ForgeStep,
    trialSteps: List<ForgeStep>,
    styleIdForBank: String?,
    savedStyleId: String?,
    onTrial: ((String) -> Unit)?,
    busy: Boolean,
    onCommand: (String, ForgeCommand) -> Unit,
    ui: ForgeWorkUi,
) {
    val colors = MaterialTheme.colorScheme
    val canRewrite = !busy && activeStep.effectiveAssessment().canUseStyle

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ForgeGroupHeader(title = stringResource(R.string.forge_edit_result_trial_heading))

        ForgeTaskSection(
            draft = draft,
            onChange = onChange,
            styleIdForBank = styleIdForBank,
            showIdentityConfig = true,
            compactDefault = true,
            ui = ui,
        )

        // Open full trial ONLY for the newly saved style.
        if (onTrial != null && !savedStyleId.isNullOrBlank()) {
            ForgeSettingRow(
                title = stringResource(R.string.forge_work_open_trial),
                showTopDivider = true,
                onClick = { onTrial(savedStyleId) },
            )
        }

        if (trialSteps.isNotEmpty()) {
            val grouped = remember(trialSteps) {
                trialSteps.groupBy { it.taskId ?: it.unitKey }
            }
            val taskMap = remember(draft.tasks) { draft.tasks.associateBy { it.id } }
            Column {
                grouped.entries.forEachIndexed { idx, (taskId, taskSteps) ->
                    if (idx > 0) {
                        HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant)
                    }
                    val taskTitle = taskMap[taskId]?.title?.ifBlank { taskMap[taskId]?.prompt?.take(28) }
                        ?: stringResource(R.string.forge_edit_result_trial_fallback, idx + 1)
                    val latestCandidateWrite = taskSteps
                        .filter { it.kind != "write_original" && (it.source == null || it.source == 0) }
                        .maxWithOrNull(compareBy<ForgeStep> { it.seq }.thenBy { it.attempt })
                    val latestOriginalWrite = taskSteps
                        .filter { it.kind == "write_original" || (it.source != null && it.source > 0) }
                        .maxWithOrNull(compareBy<ForgeStep> { it.seq }.thenBy { it.attempt })

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = taskTitle,
                                fontSize = 15.sp,
                                lineHeight = 21.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.onSurface,
                                modifier = Modifier.weight(1f),
                            )
                            if (taskId in taskMap) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(4.dp))
                                        .clickable(enabled = canRewrite) {
                                            onCommand(
                                                "runs",
                                                forgeCmd(
                                                    action = "rewrite",
                                                    stepId = activeStep.id,
                                                    taskIds = listOf(taskId),
                                                ),
                                            )
                                        }
                                        .padding(horizontal = 4.dp, vertical = 4.dp),
                                ) {
                                    Icon(
                                        imageVector = HugeIcons.Refresh01,
                                        contentDescription = null,
                                        tint = if (canRewrite) colors.primary else colors.onSurfaceVariant,
                                        modifier = Modifier.size(14.dp),
                                    )
                                    Text(
                                        text = stringResource(R.string.forge_work_trial_rewrite),
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = if (canRewrite) colors.primary else colors.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                        if (latestOriginalWrite != null) {
                            ForgeTrialPieceBlock(
                                label = stringResource(R.string.forge_work_trial_original_label),
                                step = latestOriginalWrite,
                                stale = false,
                            )
                        }
                        if (latestCandidateWrite != null) {
                            val stale = activeStep.kind == "edit" && latestCandidateWrite.seq < activeStep.seq
                            ForgeTrialPieceBlock(
                                label = stringResource(R.string.forge_work_trial_candidate_label),
                                step = latestCandidateWrite,
                                stale = stale,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ForgeTrialPieceBlock(
    label: String,
    step: ForgeStep,
    stale: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = label,
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.primary,
            )
            if (step.status != "done") {
                ForgeStatusBadge(status = step.status)
            }
            if (stale) {
                Text(
                    text = stringResource(R.string.forge_work_stale_badge),
                    fontSize = 12.sp,
                    color = colors.onSurfaceVariant,
                )
            }
        }
        if (step.status in setOf("failed", "unconfirmed")) {
            ForgeStepErrorBox(step = step)
        }
        val body = step.output?.text.orEmpty()
        if (body.isNotBlank()) {
            SelectionContainer {
                Text(
                    text = body,
                    fontSize = 16.sp,
                    lineHeight = 27.sp,
                    fontFamily = FontFamily.Serif,
                    color = colors.onSurface,
                )
            }
        }
        ForgeStepWarningsNotice(step = step)
    }
}

private fun copyTextToClipboard(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("forge_style", text))
}
