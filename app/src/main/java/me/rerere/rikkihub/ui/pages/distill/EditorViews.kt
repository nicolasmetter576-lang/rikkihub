package me.rerere.rikkihub.ui.pages.distill

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Fire
import me.rerere.hugeicons.stroke.DragDropVertical
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillBlock
import me.rerere.rikkihub.data.distill.DistillWholeDocument
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.Switch
import me.rerere.rikkihub.ui.components.ui.SwitchSize
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.ReadingScene
import me.rerere.rikkihub.ui.theme.ReadingSurface
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import sh.calvin.reorderable.ReorderableColumn

/**
 * Computed layout coordinates produced by [WholeDocumentVisualTransformation] so [drawBehind] can
 * paint decorative headers, dashed block dividers, disabled block tints, active-block focus bar,
 * and empty-block placeholder labels without inserting any non-user characters into the buffer.
 */
internal class WholeDocumentVisualPlan(
    val document: DistillWholeDocument,
    val transformedText: AnnotatedString,
    val headerStarts: IntArray,
    val headerEnds: IntArray,
    val bodyStarts: IntArray,
    val bodyEnds: IntArray,
    val resolvedTitles: List<String>,
) : OffsetMapping {
    override fun originalToTransformed(offset: Int): Int {
        val spans = document.spans
        if (spans.isEmpty()) return 0
        val clamped = offset.coerceIn(0, document.text.length)
        var low = 0
        var high = spans.lastIndex
        while (low <= high) {
            val mid = (low + high) ushr 1
            val span = spans[mid]
            when {
                clamped < span.startOffset -> high = mid - 1
                clamped > span.endOffset -> low = mid + 1
                else -> return bodyStarts[mid] + (clamped - span.startOffset)
            }
        }
        return transformedText.length
    }

    override fun transformedToOriginal(offset: Int): Int {
        val spans = document.spans
        if (spans.isEmpty()) return 0
        val clamped = offset.coerceIn(0, transformedText.length)
        var low = 0
        var high = spans.lastIndex
        while (low <= high) {
            val mid = (low + high) ushr 1
            when {
                clamped <= bodyEnds[mid] -> {
                    if (mid == 0 || clamped > bodyEnds[mid - 1]) {
                        return if (clamped <= bodyStarts[mid]) {
                            spans[mid].startOffset
                        } else {
                            spans[mid].startOffset + (clamped - bodyStarts[mid])
                        }
                    }
                    high = mid - 1
                }
                else -> low = mid + 1
            }
        }
        return document.text.length
    }
}

private fun buildWholeDocumentVisualPlan(
    doc: DistillWholeDocument,
    resolvedTitles: List<String>,
    disabledLabel: String,
    headerColor: Color,
    disabledHeaderColor: Color,
    disabledBodyColor: Color,
): WholeDocumentVisualPlan {
    val n = doc.spans.size
    if (n == 0) {
        return WholeDocumentVisualPlan(
            document = doc,
            transformedText = AnnotatedString(""),
            headerStarts = IntArray(0),
            headerEnds = IntArray(0),
            bodyStarts = IntArray(0),
            bodyEnds = IntArray(0),
            resolvedTitles = emptyList(),
        )
    }

    val headerStarts = IntArray(n)
    val headerEnds = IntArray(n)
    val bodyStarts = IntArray(n)
    val bodyEnds = IntArray(n)

    val annotated = buildAnnotatedString {
        for (i in 0 until n) {
            val span = doc.spans[i]
            val title = resolvedTitles.getOrElse(i) { span.title }
            val headerLabel = if (span.enabled) title else "$title · $disabledLabel"

            headerStarts[i] = length
            pushStyle(
                SpanStyle(
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.2.sp,
                    color = if (span.enabled) headerColor else disabledHeaderColor,
                ),
            )
            append(headerLabel)
            pop()
            headerEnds[i] = length
            append('\n')

            bodyStarts[i] = length
            val content = doc.blocks[i].content
            if (!span.enabled && content.isNotEmpty()) {
                pushStyle(SpanStyle(color = disabledBodyColor))
                append(content)
                pop()
            } else {
                append(content)
            }
            bodyEnds[i] = length

            if (i < n - 1) {
                append('\n')
            }
        }
    }

    return WholeDocumentVisualPlan(
        document = doc,
        transformedText = annotated,
        headerStarts = headerStarts,
        headerEnds = headerEnds,
        bodyStarts = bodyStarts,
        bodyEnds = bodyEnds,
        resolvedTitles = resolvedTitles,
    )
}

/**
 * Continuous whole-document editor backed by a single Compose [BasicTextField] + [DistillWholeDocument].
 *
 * - Block headers are purely visual decorations via [VisualTransformation]; the underlying text
 *   buffer contains only user prose and one plain `'\n'` structural boundary between adjacent blocks.
 * - Clipboard copies read the untransformed buffer directly, so copied cross-block selections never
 *   include decorative headings or internal sentinel characters.
 * - Seven consecutive empty blocks display seven distinct visible headers and seven tap targets
 *   mapped to seven distinct UTF-16 offsets.
 * - IME composing sessions, surrogate pairs, cross-boundary replacements, and disabled-block order
 *   are preserved intact.
 */
@Composable
internal fun WholeDocumentEditorView(
    controller: EditorSessionController,
    onAddBlockClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val doc = controller.wholeDocument
    val blocks = controller.workingBlocks
    val colors = MaterialTheme.colorScheme
    val disabledLabel = stringResource(R.string.distill_editor_disabled_badge)
    val untitledLabel = stringResource(R.string.distill_untitled)

    val resolvedTitles = blocks.map { block ->
        val builtInFallback = distillBuiltInBlockLabelRes(block.key)?.let { stringResource(it) }
        block.title.ifBlank { builtInFallback ?: untitledLabel }
    }
    val emptyPlaceholders = resolvedTitles.map { title ->
        stringResource(R.string.distill_editor_block_placeholder, title)
    }

    val visualPlan = remember(
        doc,
        resolvedTitles,
        disabledLabel,
        colors.primary,
        colors.onSurfaceVariant,
    ) {
        buildWholeDocumentVisualPlan(
            doc = doc,
            resolvedTitles = resolvedTitles,
            disabledLabel = disabledLabel,
            headerColor = colors.primary,
            disabledHeaderColor = colors.onSurfaceVariant.copy(alpha = 0.65f),
            disabledBodyColor = colors.onSurfaceVariant.copy(alpha = 0.58f),
        )
    }

    val visualTransformation = remember(visualPlan) {
        VisualTransformation { incoming ->
            if (incoming.text == visualPlan.document.text) {
                TransformedText(visualPlan.transformedText, visualPlan)
            } else {
                TransformedText(incoming, OffsetMapping.Identity)
            }
        }
    }

    val scrollState = rememberScrollState(initial = controller.wholeScrollPx)
    val scope = rememberCoroutineScope()
    val focusRequester = remember { FocusRequester() }
    val bringIntoViewRequester = remember { BringIntoViewRequester() }
    var textLayout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val textMeasurer = rememberTextMeasurer()

    LaunchedEffect(scrollState) {
        snapshotFlow { scrollState.value }
            .distinctUntilChanged()
            .collect { controller.wholeScrollPx = it }
    }

    var revealedInitialCursor by remember(controller) { mutableStateOf(false) }
    LaunchedEffect(textLayout != null) {
        val layout = textLayout ?: return@LaunchedEffect
        if (revealedInitialCursor) return@LaunchedEffect
        revealedInitialCursor = true
        val focusOrig = controller.wholeTextFieldValue.selection.end
        val focusTrans = visualPlan.originalToTransformed(focusOrig)
            .coerceIn(0, layout.layoutInput.text.length)
        if (focusOrig > 0) {
            val rect = runCatching { layout.getCursorRect(focusTrans) }.getOrNull()
            if (rect != null && controller.wholeScrollPx == 0 && rect.top > 200f) {
                bringIntoViewRequester.bringIntoView(
                    Rect(
                        left = 0f,
                        top = (rect.top - 48f).coerceAtLeast(0f),
                        right = rect.right.coerceAtLeast(1f),
                        bottom = rect.bottom + 48f,
                    ),
                )
            }
        }
    }

    if (blocks.isEmpty()) {
        Box(
            modifier = modifier.fillMaxSize().padding(AppSpacing.md),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.distill_editor_empty_blocks),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                )
                Button(onClick = onAddBlockClick) {
                    Icon(HugeIcons.Add01, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.distill_editor_add_block))
                }
            }
        }
        return
    }

    Column(modifier = modifier.fillMaxSize()) {
        // Quick block-jump strip: shows all blocks (including empty & disabled) in exact order
        // and lets users jump straight to any block's cursor position in one tap.
        LazyRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp),
            contentPadding = PaddingValues(horizontal = AppSpacing.sm),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(blocks, key = { it.id }) { block ->
                val idx = blocks.indexOfFirst { it.id == block.id }
                val label = resolvedTitles.getOrElse(idx) { block.title }
                val active = controller.focusedBlockId == block.id
                Surface(
                    onClick = {
                        controller.focusBlockInWholeView(block.id, atEnd = true)
                        focusRequester.requestFocus()
                        val layout = textLayout
                        if (layout != null && idx in visualPlan.bodyStarts.indices) {
                            val targetOffset = visualPlan.bodyStarts[idx].coerceIn(0, layout.layoutInput.text.length)
                            val rect = runCatching { layout.getCursorRect(targetOffset) }.getOrNull()
                            if (rect != null) {
                                scope.launch {
                                    bringIntoViewRequester.bringIntoView(
                                        Rect(
                                            left = 0f,
                                            top = (rect.top - 48f).coerceAtLeast(0f),
                                            right = rect.right.coerceAtLeast(1f),
                                            bottom = rect.bottom + 48f,
                                        ),
                                    )
                                }
                            }
                        }
                    },
                    shape = MaterialTheme.shapes.small,
                    color = when {
                        active -> colors.primaryContainer
                        !block.enabled -> colors.surfaceContainerLow.copy(alpha = 0.6f)
                        else -> colors.surfaceContainerLow
                    },
                    contentColor = when {
                        active -> colors.onPrimaryContainer
                        !block.enabled -> colors.onSurfaceVariant.copy(alpha = 0.55f)
                        else -> colors.onSurfaceVariant
                    },
                    modifier = Modifier.testTag("distill_whole_jump_${block.id}"),
                ) {
                    Text(
                        text = if (block.enabled) label else "$label · $disabledLabel",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }
        }

        // Continuous reading-styled editor canvas
        ReadingSurface(
            scene = ReadingScene.EDIT,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = AppSpacing.sm)
                .clip(MaterialTheme.shapes.medium)
                .border(0.65.dp, colors.outlineVariant, MaterialTheme.shapes.medium),
        ) {
            val surfaceColors = MaterialTheme.colorScheme
            val bodyTextStyle = MaterialTheme.typography.bodyMedium.copy(
                fontSize = 15.sp,
                lineHeight = 24.sp,
                color = surfaceColors.onSurface,
            )
            val placeholderStyle = TextStyle(
                fontSize = 14.sp,
                lineHeight = 24.sp,
                color = surfaceColors.onSurfaceVariant.copy(alpha = 0.45f),
            )
            val dividerColor = surfaceColors.outlineVariant.copy(alpha = 0.7f)
            val headerPillColor = surfaceColors.primaryContainer.copy(alpha = 0.32f)
            val disabledPillColor = surfaceColors.surfaceContainerHighest.copy(alpha = 0.55f)
            val disabledBlockTint = surfaceColors.surfaceContainerLow.copy(alpha = 0.45f)
            val focusBarColor = surfaceColors.primary
            val activeBlockId = controller.focusedBlockId
            val fieldContentDesc = stringResource(R.string.distill_editor_whole)

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                BasicTextField(
                    value = controller.wholeTextFieldValue,
                    onValueChange = controller::onWholeTextFieldValueChange,
                    textStyle = bodyTextStyle,
                    cursorBrush = SolidColor(surfaceColors.primary),
                    visualTransformation = visualTransformation,
                    onTextLayout = { textLayout = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 280.dp)
                        .focusRequester(focusRequester)
                        .bringIntoViewRequester(bringIntoViewRequester)
                        .semantics { contentDescription = fieldContentDesc }
                        .testTag("distill_whole_editor_field")
                        .drawBehind {
                            val layout = textLayout ?: return@drawBehind
                            val layoutLen = layout.layoutInput.text.length
                            if (layoutLen != visualPlan.transformedText.length) return@drawBehind

                            val dashEffect = PathEffect.dashPathEffect(
                                floatArrayOf(4.dp.toPx(), 3.dp.toPx()),
                            )
                            val pillRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx())
                            val pillPadH = 5.dp.toPx()
                            val pillPadV = 1.dp.toPx()

                            for (i in visualPlan.document.spans.indices) {
                                val span = visualPlan.document.spans[i]
                                val hStart = visualPlan.headerStarts[i].coerceIn(0, layoutLen)
                                val hEnd = visualPlan.headerEnds[i].coerceIn(hStart, layoutLen)
                                val bStart = visualPlan.bodyStarts[i].coerceIn(0, layoutLen)
                                val bEnd = visualPlan.bodyEnds[i].coerceIn(bStart, layoutLen)

                                val hLine = layout.getLineForOffset(hStart)
                                val hEndLine = layout.getLineForOffset((hEnd - 1).coerceAtLeast(hStart))
                                val hTop = layout.getLineTop(hLine)
                                val hBottom = layout.getLineBottom(hEndLine)
                                val bStartLine = layout.getLineForOffset(bStart)
                                val bEndLine = layout.getLineForOffset(bEnd)
                                val bBottom = layout.getLineBottom(bEndLine)

                                // Subtle dashed divider above blocks 1..N-1
                                if (i > 0) {
                                    val y = (hTop - 1.dp.toPx()).coerceAtLeast(0f)
                                    drawLine(
                                        color = dividerColor,
                                        start = Offset(0f, y),
                                        end = Offset(size.width, y),
                                        strokeWidth = 0.75.dp.toPx(),
                                        pathEffect = dashEffect,
                                    )
                                }

                                // Disabled block subtle background wash
                                if (!span.enabled) {
                                    drawRoundRect(
                                        color = disabledBlockTint,
                                        topLeft = Offset(0f, hTop),
                                        size = Size(size.width, (bBottom - hTop).coerceAtLeast(0f)),
                                        cornerRadius = pillRadius,
                                    )
                                }

                                // Decorative header pill (handles both single-line and wrapped long titles)
                                val headerWidth = when {
                                    hEnd <= hStart -> 0f
                                    hEndLine > hLine -> size.width
                                    else -> (layout.getLineRight(hLine) + pillPadH * 2f).coerceAtMost(size.width)
                                }
                                if (headerWidth > 0f) {
                                    drawRoundRect(
                                        color = if (span.enabled) headerPillColor else disabledPillColor,
                                        topLeft = Offset(-pillPadH * 0.6f, hTop + pillPadV),
                                        size = Size(
                                            width = headerWidth,
                                            height = (hBottom - hTop - pillPadV * 2f).coerceAtLeast(0f),
                                        ),
                                        cornerRadius = pillRadius,
                                    )
                                }

                                // Active block left focus bar
                                if (span.blockId == activeBlockId) {
                                    drawRect(
                                        color = focusBarColor,
                                        topLeft = Offset(-6.dp.toPx(), hTop + 2.dp.toPx()),
                                        size = Size(2.5.dp.toPx(), (bBottom - hTop - 4.dp.toPx()).coerceAtLeast(8.dp.toPx())),
                                    )
                                }

                                // Empty block visible tap target placeholder
                                if (span.length == 0) {
                                    val placeholder = emptyPlaceholders.getOrElse(i) { "" }
                                    val availWidth = (size.width - 4.dp.toPx()).toInt()
                                    if (placeholder.isNotEmpty() && availWidth > 0) {
                                        val measured = textMeasurer.measure(
                                            text = AnnotatedString(placeholder),
                                            style = placeholderStyle,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            constraints = Constraints(maxWidth = availWidth),
                                        )
                                        val bTop = layout.getLineTop(bStartLine)
                                        drawText(
                                            textLayoutResult = measured,
                                            topLeft = Offset(2.dp.toPx(), bTop),
                                        )
                                    }
                                }
                            }
                        },
                )
            }
        }
    }
}

/**
 * Per-block view editor displaying all blocks in exact order (including disabled blocks),
 * supporting drag-to-reorder + accessible Move Up/Down, rename, enable/disable toggle,
 * inline editing with preserved cursor/selection/IME state, single-block re-extraction,
 * delete (undoable), and adding new custom blocks.
 */
@Composable
internal fun BlocksEditorView(
    controller: EditorSessionController,
    onReExtractBlock: (blockId: String) -> Unit,
    onAdjustBlock: ((blockId: String) -> Unit)? = null,
    onAddBlockToFurnace: ((blockId: String) -> Unit)? = null,
    onAddBlockClick: () -> Unit,
    onCopyText: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val blocks = controller.workingBlocks
    val haptic = LocalHapticFeedback.current
    val scrollState = rememberScrollState(initial = controller.blocksScrollPx)
    var renamingBlock by remember { mutableStateOf<DistillBlock?>(null) }

    LaunchedEffect(scrollState) {
        snapshotFlow { scrollState.value }
            .distinctUntilChanged()
            .collect { controller.blocksScrollPx = it }
    }

    // Remember latest callbacks for ReorderableColumn.onSettle so stale closures can never corrupt order.
    val latestOnMove by rememberUpdatedState(controller::moveBlock)

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(horizontal = AppSpacing.sm, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (blocks.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(R.string.distill_editor_empty_blocks),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            val byId = remember(blocks) { blocks.associateBy { it.id } }
            ReorderableColumn(
                list = blocks.map { it.id },
                onSettle = { from, to ->
                    latestOnMove(from, to)
                },
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) { index, id, isDragging ->
                val block = byId[id] ?: return@ReorderableColumn
                key(id) {
                    ReorderableItem {
                        BlockEditorCard(
                            block = block,
                            index = index,
                            totalCount = blocks.size,
                            fieldValue = controller.blockTextFieldValues[block.id]
                                ?: TextFieldValue(block.content),
                            isFocused = controller.focusedBlockId == block.id,
                            isDragging = isDragging,
                            dragHandleModifier = Modifier
                                .size(30.dp)
                                .draggableHandle(
                                    onDragStarted = {
                                        haptic.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                                    },
                                    onDragStopped = {
                                        haptic.performHapticFeedback(HapticFeedbackType.GestureEnd)
                                    },
                                ),
                            onValueChange = { controller.onBlockTextFieldValueChange(block.id, it) },
                            onFocused = { controller.onBlockFocused(block.id) },
                            onEnabledChange = { controller.setBlockEnabled(block.id, it) },
                            onRename = { renamingBlock = block },
                            onMoveUp = { controller.moveBlock(index, index - 1) },
                            onMoveDown = { controller.moveBlock(index, index + 1) },
                            onAdjust = onAdjustBlock?.let { cb -> { cb(block.id) } },
                            onAddToFurnace = onAddBlockToFurnace?.let { cb -> { cb(block.id) } },
                            onReExtract = { onReExtractBlock(block.id) },
                            onCopy = { if (block.content.isNotEmpty()) onCopyText(block.content) },
                            onDelete = { controller.deleteBlock(block.id) },
                        )
                    }
                }
            }
        }

        TextButton(
            onClick = onAddBlockClick,
            modifier = Modifier.fillMaxWidth().testTag("distill_blocks_add"),
        ) {
            Icon(HugeIcons.Add01, null, modifier = Modifier.size(17.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.distill_editor_add_block))
        }
    }

    renamingBlock?.let { target ->
        RenameBlockDialog(
            initialTitle = target.title,
            onConfirm = { newTitle ->
                controller.renameBlock(target.id, newTitle)
                renamingBlock = null
            },
            onDismiss = { renamingBlock = null },
        )
    }
}

@Composable
private fun BlockEditorCard(
    block: DistillBlock,
    index: Int,
    totalCount: Int,
    fieldValue: TextFieldValue,
    isFocused: Boolean,
    isDragging: Boolean,
    dragHandleModifier: Modifier,
    onValueChange: (TextFieldValue) -> Unit,
    onFocused: () -> Unit,
    onEnabledChange: (Boolean) -> Unit,
    onRename: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onAdjust: (() -> Unit)? = null,
    onAddToFurnace: (() -> Unit)? = null,
    onReExtract: () -> Unit,
    onCopy: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.medium
    var menuOpen by remember { mutableStateOf(false) }
    val bringIntoView = remember { BringIntoViewRequester() }
    val fallbackLabel = distillBuiltInBlockLabelRes(block.key)?.let { stringResource(it) }.orEmpty()
    val displayTitle = block.toReadableLabel(fallbackLabel)
    val placeholderText = stringResource(R.string.distill_editor_block_placeholder, displayTitle)

    LaunchedEffect(isFocused) {
        if (isFocused) {
            bringIntoView.bringIntoView()
        }
    }

    Surface(
        shape = shape,
        color = if (block.enabled) colors.surface else colors.surfaceContainerLow.copy(alpha = 0.55f),
        modifier = Modifier
            .fillMaxWidth()
            .scale(if (isDragging) 0.98f else 1f)
            .bringIntoViewRequester(bringIntoView)
            .border(
                width = if (isFocused) 1.dp else 0.65.dp,
                color = if (isFocused) colors.primary.copy(alpha = 0.7f) else colors.outlineVariant.copy(alpha = 0.7f),
                shape = shape,
            )
            .testTag("distill_block_card_${block.id}"),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Box(
                        modifier = dragHandleModifier.testTag("distill_block_drag_${block.id}"),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = HugeIcons.DragDropVertical,
                            contentDescription = stringResource(R.string.distill_editor_drag_handle),
                            tint = colors.onSurfaceVariant.copy(alpha = 0.7f),
                            modifier = Modifier.size(16.dp),
                        )
                    }

                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .clip(MaterialTheme.shapes.extraSmall)
                            .clickable(onClick = onRename)
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = displayTitle,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = if (block.enabled) colors.onSurface else colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (!block.enabled) {
                            Surface(
                                shape = MaterialTheme.shapes.extraSmall,
                                color = colors.surfaceContainerHighest,
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_editor_disabled_badge),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                )
                            }
                        }
                    }

                    IconButton(
                        onClick = onReExtract,
                        modifier = Modifier.size(30.dp).testTag("distill_block_reextract_${block.id}"),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Refresh01,
                            contentDescription = stringResource(R.string.distill_editor_reextract_block),
                            tint = colors.primary,
                            modifier = Modifier.size(15.dp),
                        )
                    }

                    Switch(
                        checked = block.enabled,
                        onCheckedChange = onEnabledChange,
                        size = SwitchSize.Small,
                        contentDescription = stringResource(
                            if (block.enabled) R.string.distill_editor_disable_block
                            else R.string.distill_editor_enable_block,
                        ),
                        modifier = Modifier.testTag("distill_block_switch_${block.id}"),
                    )

                    Box {
                        IconButton(
                            onClick = { menuOpen = true },
                            modifier = Modifier.size(30.dp).testTag("distill_block_more_${block.id}"),
                        ) {
                            Icon(
                                imageVector = HugeIcons.MoreVertical,
                                contentDescription = stringResource(R.string.more_options),
                                modifier = Modifier.size(16.dp),
                            )
                        }
                        DropdownMenu(
                            expanded = menuOpen,
                            onDismissRequest = { menuOpen = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.distill_editor_rename_block)) },
                                leadingIcon = { Icon(HugeIcons.PencilEdit01, null, modifier = Modifier.size(16.dp)) },
                                onClick = {
                                    menuOpen = false
                                    onRename()
                                },
                            )
                            if (onAdjust != null) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.distill_adjust_block_action)) },
                                    leadingIcon = { Icon(HugeIcons.Sparkles, null, modifier = Modifier.size(16.dp)) },
                                    onClick = {
                                        menuOpen = false
                                        onAdjust()
                                    },
                                )
                            }
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.distill_editor_reextract_block)) },
                                leadingIcon = { Icon(HugeIcons.Refresh01, null, modifier = Modifier.size(16.dp)) },
                                onClick = {
                                    menuOpen = false
                                    onReExtract()
                                },
                            )
                            if (index > 0) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.distill_move_up)) },
                                    leadingIcon = { Icon(HugeIcons.ArrowUp01, null, modifier = Modifier.size(16.dp)) },
                                    onClick = {
                                        menuOpen = false
                                        onMoveUp()
                                    },
                                )
                            }
                            if (index < totalCount - 1) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.distill_move_down)) },
                                    leadingIcon = { Icon(HugeIcons.ArrowDown01, null, modifier = Modifier.size(16.dp)) },
                                    onClick = {
                                        menuOpen = false
                                        onMoveDown()
                                    },
                                )
                            }
                            if (block.content.isNotEmpty()) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.copy)) },
                                    leadingIcon = { Icon(HugeIcons.Copy01, null, modifier = Modifier.size(16.dp)) },
                                    onClick = {
                                        menuOpen = false
                                        onCopy()
                                    },
                                )
                            }
                            if (onAddToFurnace != null && block.content.isNotBlank()) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.distill_furnace_add_action)) },
                                    leadingIcon = { Icon(HugeIcons.Fire, null, modifier = Modifier.size(16.dp)) },
                                    onClick = {
                                        menuOpen = false
                                        onAddToFurnace()
                                    },
                                )
                            }
                            if (totalCount > 1) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.distill_editor_delete_block)) },
                                    leadingIcon = {
                                        Icon(
                                            HugeIcons.Delete01,
                                            null,
                                            tint = colors.error,
                                            modifier = Modifier.size(16.dp),
                                        )
                                    },
                                    onClick = {
                                        menuOpen = false
                                        onDelete()
                                    },
                                )
                            }
                        }
                    }
                }
            }

            // Block content field
            val bodyStyle = MaterialTheme.typography.bodyMedium.copy(
                fontSize = 14.sp,
                lineHeight = 22.sp,
                color = if (block.enabled) colors.onSurface else colors.onSurfaceVariant.copy(alpha = 0.7f),
            )
            BasicTextField(
                value = fieldValue,
                onValueChange = onValueChange,
                textStyle = bodyStyle,
                cursorBrush = SolidColor(colors.primary),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .clip(MaterialTheme.shapes.small)
                    .background(colors.surface)
                    .border(0.5.dp, colors.outlineVariant.copy(alpha = 0.7f), MaterialTheme.shapes.small)
                    .onFocusChanged { if (it.isFocused) onFocused() }
                    .semantics { contentDescription = displayTitle }
                    .padding(horizontal = 10.dp, vertical = 8.dp)
                    .testTag("distill_block_input_${block.id}"),
                decorationBox = { innerField ->
                    Box {
                        if (fieldValue.text.isEmpty()) {
                            Text(
                                text = placeholderText,
                                style = bodyStyle,
                                color = colors.onSurfaceVariant.copy(alpha = 0.45f),
                            )
                        }
                        innerField()
                    }
                },
            )
        }
    }
}

/** Keeps half-typed requests of a dismissed sheet for the rest of the process; touched from the main thread only. */
internal object SheetInputDrafts {
    private const val MAX_DRAFTS = 32
    private val drafts = LinkedHashMap<String, Map<String, String>>()

    fun get(key: String): Map<String, String> = drafts[key].orEmpty()

    fun put(key: String, fields: Map<String, String>) {
        drafts.remove(key)
        if (fields.values.all { it.isBlank() }) return
        drafts[key] = fields
        if (drafts.size > MAX_DRAFTS) drafts.remove(drafts.keys.first())
    }
}

/** Text of an edit sheet that survives an accidental outside tap; [discard] is for an explicit cancel or save. */
internal class SheetTextDraft(private val initial: String, restored: String?) {
    var value by mutableStateOf(restored ?: initial)
    internal val pending: String get() = if (value == initial) "" else value

    fun discard() {
        value = initial
    }
}

@Composable
internal fun rememberSheetTextDraft(key: String, initial: String): SheetTextDraft {
    val draft = remember(key, initial) { SheetTextDraft(initial, SheetInputDrafts.get(key)[initial]) }
    DisposableEffect(key, draft) {
        onDispose { SheetInputDrafts.put(key, mapOf(initial to draft.pending)) }
    }
    return draft
}

/**
 * Dismiss callback for sheets that sometimes refuse to close: Material has already hidden the sheet by the time
 * it asks, so a refused dismissal must show it again instead of leaving an invisible window over the page.
 */
@Composable
internal fun rememberGuardedSheetDismiss(
    sheetState: SheetState,
    locked: Boolean,
    onDismiss: () -> Unit,
): () -> Unit {
    val scope = rememberCoroutineScope()
    val currentLocked by rememberUpdatedState(locked)
    val currentOnDismiss by rememberUpdatedState(onDismiss)
    val dismiss: () -> Unit = {
        if (currentLocked) {
            scope.launch { sheetState.show() }
        } else {
            currentOnDismiss()
        }
    }
    return dismiss
}

@Composable
internal fun AddCustomBlockDialog(
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var title by remember { mutableStateOf("") }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = AppSpacing.sm)
                .padding(bottom = AppSpacing.md),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.distill_editor_add_block),
                    style = MaterialTheme.typography.compactSheetTitle,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onDismiss, modifier = Modifier.size(36.dp)) {
                    Icon(HugeIcons.Cancel01, stringResource(R.string.distill_close), modifier = Modifier.size(18.dp))
                }
            }
            HorizontalDivider(thickness = 0.65.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            OutlinedTextField(
                value = title,
                onValueChange = { title = it },
                placeholder = { Text(stringResource(R.string.distill_editor_block_title_hint)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("distill_add_block_title"),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.distill_cancel))
                }
                Button(
                    onClick = { onConfirm(title.trim()) },
                    enabled = title.isNotBlank(),
                    modifier = Modifier.weight(1f).testTag("distill_add_block_confirm"),
                ) {
                    Text(stringResource(R.string.add))
                }
            }
        }
    }
}

@Composable
private fun RenameBlockDialog(
    initialTitle: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var title by remember(initialTitle) { mutableStateOf(initialTitle) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = AppSpacing.sm)
                .padding(bottom = AppSpacing.md),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.distill_editor_rename_block),
                    style = MaterialTheme.typography.compactSheetTitle,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onDismiss, modifier = Modifier.size(36.dp)) {
                    Icon(HugeIcons.Cancel01, stringResource(R.string.distill_close), modifier = Modifier.size(18.dp))
                }
            }
            HorizontalDivider(thickness = 0.65.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            OutlinedTextField(
                value = title,
                onValueChange = { title = it },
                placeholder = { Text(stringResource(R.string.distill_editor_block_title_hint)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("distill_rename_block_title"),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.distill_cancel))
                }
                Button(
                    onClick = { onConfirm(title.trim()) },
                    enabled = title.isNotBlank(),
                    modifier = Modifier.weight(1f).testTag("distill_rename_block_confirm"),
                ) {
                    Text(stringResource(R.string.distill_confirm))
                }
            }
        }
    }
}
