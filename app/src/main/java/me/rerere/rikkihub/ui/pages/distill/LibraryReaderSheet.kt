package me.rerere.rikkihub.ui.pages.distill

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.contextmenu.builder.item
import androidx.compose.foundation.text.contextmenu.modifier.appendTextContextMenuComponents
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.rememberSelectionState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowExpand01
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.ArrowShrink01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillBlock
import me.rerere.rikkihub.data.distill.DistillFurnaceInput
import me.rerere.rikkihub.data.distill.DistillFurnaceInputPart
import me.rerere.rikkihub.data.distill.DistillFurnaceItemKind
import me.rerere.rikkihub.data.distill.DistillStyleSummary
import me.rerere.rikkihub.ui.components.richtext.anchoredSpan
import me.rerere.rikkihub.ui.components.richtext.withAnchors
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.theme.ReadingScene
import me.rerere.rikkihub.ui.theme.ReadingSurface
import me.rerere.rikkihub.ui.theme.amoledOutline

private data object ReaderMenuFurnaceKey

/**
 * Half-screen reading sheet that expands to full screen via the top drag handle or toggle button.
 *
 * Gesture ownership is explicitly separated:
 * - Only the top drag handle resizes/dismisses the panel, keeping prose scrolling, text selection,
 *   and horizontal switching along [items] conflict-free.
 * - Body prose is rendered inside [ReadingSurface] ([ReadingScene.READ]) + [SelectionContainer],
 *   with explicit Prev / Next buttons alongside horizontal paging.
 */
@Composable
internal fun LibraryReaderSheet(
    items: List<DistillStyleSummary>,
    activeStyleId: String,
    browseView: DistillBrowseView,
    expanded: Boolean,
    fullStyle: Boolean,
    loadFullBlocks: suspend (String) -> List<DistillBlock>,
    onActiveStyleChange: (String) -> Unit,
    onExpandedChange: (Boolean) -> Unit,
    onFullStyleChange: (Boolean) -> Unit,
    onCopyText: (String) -> Unit,
    onEditStyle: (String) -> Unit,
    onReadSamples: (String) -> Unit,
    onMergeStyle: ((String) -> Unit)? = null,
    pickingForAssistantName: String? = null,
    onAddSelectionToFurnace: ((List<DistillFurnaceInput>) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    if (items.isEmpty()) {
        LaunchedEffect(Unit) { onDismiss() }
        return
    }
    val initialIndex = remember(items, activeStyleId) {
        items.indexOfFirst { it.id == activeStyleId }.coerceAtLeast(0)
    }
    val pagerState = rememberPagerState(initialPage = initialIndex, pageCount = { items.size })
    val scope = rememberCoroutineScope()

    LaunchedEffect(activeStyleId, items) {
        val target = items.indexOfFirst { it.id == activeStyleId }
        if (target >= 0 && target != pagerState.currentPage) {
            pagerState.scrollToPage(target)
        }
    }
    LaunchedEffect(pagerState, items) {
        snapshotFlow { pagerState.currentPage }
            .distinctUntilChanged()
            .collect { page ->
                items.getOrNull(page)?.let { onActiveStyleChange(it.id) }
            }
    }

    val currentItem = items.getOrNull(pagerState.currentPage) ?: items.first()

    BackHandler(onBack = {
        if (expanded) onExpandedChange(false) else onDismiss()
    })

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .testTag("distill_reader_overlay"),
    ) {
        val maxHeightDp = maxHeight
        val targetHeight by animateDpAsState(
            targetValue = if (expanded) maxHeightDp else maxHeightDp * 0.64f,
            label = "distill_reader_height",
        )
        val sheetShape = if (expanded) RoundedCornerShape(0.dp) else RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = if (expanded) 0.5f else 0.34f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                ),
        )

        Surface(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(targetHeight)
                .then(if (expanded) Modifier.statusBarsPadding() else Modifier)
                .amoledOutline(sheetShape)
                .testTag("distill_reader_sheet"),
            shape = sheetShape,
            color = LocalFinishes.current.paper,
            tonalElevation = 2.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .navigationBarsPadding(),
            ) {
                var dragAccum by remember { mutableFloatStateOf(0f) }
                val handleDesc = stringResource(
                    if (expanded) R.string.distill_reader_collapse else R.string.distill_reader_expand,
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("distill_reader_drag_handle")
                        .semantics { contentDescription = handleDesc }
                        .pointerInput(expanded) {
                            detectVerticalDragGestures(
                                onDragStart = { dragAccum = 0f },
                                onVerticalDrag = { _, dragAmount -> dragAccum += dragAmount },
                                onDragEnd = {
                                    when {
                                        dragAccum < -48f -> onExpandedChange(true)
                                        dragAccum > 72f -> if (expanded) onExpandedChange(false) else onDismiss()
                                    }
                                    dragAccum = 0f
                                },
                                onDragCancel = { dragAccum = 0f },
                            )
                        }
                        .padding(top = 10.dp, bottom = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(width = 40.dp, height = 4.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)),
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AppSpacing.sm, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = currentItem.name.ifBlank { stringResource(R.string.distill_untitled) },
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(
                                    R.string.distill_reader_position,
                                    pagerState.currentPage + 1,
                                    items.size,
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (browseView != DistillBrowseView.Summary && !fullStyle) {
                                TextButton(
                                    onClick = { onFullStyleChange(true) },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    modifier = Modifier.heightIn(min = 28.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.distill_reader_all_blocks),
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }

                    TextButton(onClick = { onReadSamples(currentItem.id) }) {
                        Text(stringResource(R.string.distill_trial_tab_samples), maxLines = 1)
                    }
                    IconButton(
                        onClick = { onExpandedChange(!expanded) },
                        modifier = Modifier.testTag("distill_reader_toggle_expand"),
                    ) {
                        Icon(
                            imageVector = if (expanded) HugeIcons.ArrowShrink01 else HugeIcons.ArrowExpand01,
                            contentDescription = stringResource(
                                if (expanded) R.string.distill_reader_collapse else R.string.distill_reader_expand,
                            ),
                            modifier = Modifier.size(19.dp),
                        )
                    }
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.testTag("distill_reader_close"),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = stringResource(R.string.distill_close),
                            modifier = Modifier.size(19.dp),
                        )
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                ReadingSurface(
                    scene = ReadingScene.READ,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                ) {
                    HorizontalPager(
                        state = pagerState,
                        modifier = Modifier.fillMaxSize(),
                        key = { index -> items[index].id },
                    ) { page ->
                        val item = items[page]
                        val fullBlocks by produceState(
                            initialValue = item.toFallbackBlocks(),
                            key1 = item.id,
                            key2 = item.revision,
                        ) {
                            val loaded = runCatching { loadFullBlocks(item.id) }.getOrNull()
                            if (loaded != null && loaded.isNotEmpty()) {
                                value = loaded
                            }
                        }
                        ReaderStyleContent(
                            item = item,
                            blocks = fullBlocks,
                            browseView = if (fullStyle) DistillBrowseView.Summary else browseView,
                            showAllBlocks = fullStyle || browseView == DistillBrowseView.Summary,
                            onAddSelectionToFurnace = onAddSelectionToFurnace,
                        )
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                val currentBlocks by produceState(
                    initialValue = currentItem.toFallbackBlocks(),
                    key1 = currentItem.id,
                    key2 = currentItem.revision,
                ) {
                    val loaded = runCatching { loadFullBlocks(currentItem.id) }.getOrNull()
                    if (loaded != null && loaded.isNotEmpty()) value = loaded
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AppSpacing.sm, vertical = AppSpacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    IconButton(
                        onClick = {
                            if (pagerState.currentPage > 0) {
                                scope.launch { pagerState.animateScrollToPage(pagerState.currentPage - 1) }
                            }
                        },
                        enabled = pagerState.currentPage > 0,
                        modifier = Modifier.testTag("distill_reader_prev"),
                    ) {
                        Icon(
                            HugeIcons.ArrowLeft01,
                            stringResource(R.string.distill_reader_prev),
                            modifier = Modifier.size(19.dp),
                        )
                    }
                    IconButton(
                        onClick = {
                            if (pagerState.currentPage < items.lastIndex) {
                                scope.launch { pagerState.animateScrollToPage(pagerState.currentPage + 1) }
                            }
                        },
                        enabled = pagerState.currentPage < items.lastIndex,
                        modifier = Modifier.testTag("distill_reader_next"),
                    ) {
                        Icon(
                            HugeIcons.ArrowRight01,
                            stringResource(R.string.distill_reader_next),
                            modifier = Modifier.size(19.dp),
                        )
                    }

                    Spacer(modifier = Modifier.weight(1f))

                    IconButton(
                        onClick = {
                            val text = collectReadableText(
                                blocks = currentBlocks,
                                browseView = if (fullStyle) DistillBrowseView.Summary else browseView,
                                showAll = fullStyle || browseView == DistillBrowseView.Summary,
                                fallbackSummary = currentItem.effectiveSummary,
                            )
                            if (text.isNotBlank()) onCopyText(text)
                        },
                        modifier = Modifier.size(36.dp).testTag("distill_reader_copy"),
                    ) {
                        Icon(
                            HugeIcons.Copy01,
                            stringResource(R.string.distill_action_copy_text),
                            modifier = Modifier.size(18.dp),
                        )
                    }

                    if (onMergeStyle != null) {
                        OutlinedButton(
                            onClick = { onMergeStyle(currentItem.id) },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            modifier = Modifier.testTag("distill_reader_merge"),
                        ) {
                            Text(
                                text = stringResource(
                                    if (pickingForAssistantName != null) R.string.distill_library_add_to_target
                                    else R.string.distill_library_use_for_assistant,
                                ),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    Button(
                        onClick = { onEditStyle(currentItem.id) },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("distill_reader_edit"),
                    ) {
                        Icon(HugeIcons.PencilEdit01, null, modifier = Modifier.size(15.dp))
                        Text(
                            text = stringResource(R.string.distill_action_edit),
                            maxLines = 1,
                            modifier = Modifier.padding(start = 5.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ReaderStyleContent(
    item: DistillStyleSummary,
    blocks: List<DistillBlock>,
    browseView: DistillBrowseView,
    showAllBlocks: Boolean,
    onAddSelectionToFurnace: ((List<DistillFurnaceInput>) -> Unit)? = null,
) {
    val visibleBlocks = remember(blocks, browseView, showAllBlocks) {
        if (showAllBlocks) {
            blocks.filter { it.enabled && it.content.isNotBlank() }
        } else {
            when (browseView) {
                DistillBrowseView.Summary -> blocks.filter { it.enabled && it.content.isNotBlank() }
                is DistillBrowseView.BuiltInBlock -> blocks.filter { it.key == browseView.key && it.content.isNotBlank() }
                is DistillBrowseView.CustomBlock -> blocks.filter { it.id == browseView.blockId && it.content.isNotBlank() }
            }
        }
    }
    val selectionState = rememberSelectionState()
    val addToFurnaceLabel = stringResource(R.string.distill_furnace_add_action)

    SelectionContainer(
        state = selectionState,
        modifier = if (onAddSelectionToFurnace != null) {
            Modifier.appendTextContextMenuComponents {
                if (selectionState.selectedTexts.all { it.text.isBlank() }) return@appendTextContextMenuComponents
                item(key = ReaderMenuFurnaceKey, label = addToFurnaceLabel) {
                    val inputs = resolveReaderSelectionFurnaceInputs(
                        styleId = item.id,
                        styleName = item.name,
                        visibleBlocks = visibleBlocks,
                        selectedTexts = selectionState.selectedTexts,
                    )
                    selectionState.clear()
                    if (inputs.isNotEmpty()) {
                        onAddSelectionToFurnace(inputs)
                    }
                    close()
                }
            }
        } else Modifier,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AppSpacing.md, vertical = AppSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (showAllBlocks && item.summary.isNotBlank()) {
                Text(
                    text = item.summary,
                    style = MaterialTheme.typography.bodyMedium.copy(lineHeight = 23.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (visibleBlocks.isEmpty()) {
                Text(
                    text = stringResource(R.string.distill_reader_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = AppSpacing.md),
                )
            } else {
                visibleBlocks.forEachIndexed { idx, block ->
                    val anchoredBody = remember(block.id, block.content, idx) {
                        AnnotatedString(block.content).withAnchors(listOf(idx))
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        val fallbackLabel = distillBuiltInBlockLabelRes(block.key)?.let { stringResource(it) }.orEmpty()
                        Text(
                            text = block.toReadableLabel(fallbackLabel),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = anchoredBody,
                            style = MaterialTheme.typography.bodyLarge.copy(lineHeight = 26.sp),
                        )
                    }
                }
            }
        }
    }
}

private fun resolveReaderSelectionFurnaceInputs(
    styleId: String,
    styleName: String,
    visibleBlocks: List<DistillBlock>,
    selectedTexts: List<AnnotatedString>,
): List<DistillFurnaceInput> {
    val nonEmpty = selectedTexts.filter { it.text.isNotBlank() }
    if (nonEmpty.isEmpty()) return emptyList()

    val spansByBlockIdx = LinkedHashMap<Int, MutableList<Pair<Int, Int>>>()
    for (part in nonEmpty) {
        val span = part.anchoredSpan() ?: continue
        val blockIdx = span.block.firstOrNull() ?: continue
        val block = visibleBlocks.getOrNull(blockIdx) ?: continue
        if (span.start in 0 until span.end &&
            span.end <= block.content.length &&
            block.content.substring(span.start, span.end) == span.text
        ) {
            spansByBlockIdx.getOrPut(blockIdx) { mutableListOf() }.add(span.start to span.end)
        }
    }

    val inputs = ArrayList<DistillFurnaceInput>()
    for ((blockIdx, ranges) in spansByBlockIdx) {
        val block = visibleBlocks.getOrNull(blockIdx) ?: continue
        val rawStart = ranges.minOf { it.first }.coerceIn(0, block.content.length)
        val rawEnd = ranges.maxOf { it.second }.coerceIn(rawStart, block.content.length)
        if (rawStart >= rawEnd) continue
        val rawSlice = block.content.substring(rawStart, rawEnd)
        val trimmed = rawSlice.trim()
        if (trimmed.isEmpty()) continue
        val lead = rawSlice.indexOf(trimmed)
        val start = rawStart + lead
        val end = start + trimmed.length
        if (start in 0 until end && end <= block.content.length && block.content.substring(start, end) == trimmed) {
            inputs.add(
                DistillFurnaceInput(
                    kind = DistillFurnaceItemKind.EXCERPT,
                    styleId = styleId,
                    blockId = block.id,
                    start = start,
                    end = end,
                    quote = trimmed,
                ),
            )
        }
    }
    if (inputs.isNotEmpty()) return inputs

    // Fallback when selection came from unanchored summary text.
    val fallbackText = nonEmpty.joinToString("\n") { it.text }.trim()
    if (fallbackText.isEmpty()) return emptyList()
    return listOf(
        DistillFurnaceInput(
            kind = DistillFurnaceItemKind.TEXT,
            title = styleName,
            parts = listOf(DistillFurnaceInputPart(text = fallbackText)),
        ),
    )
}

private fun DistillStyleSummary.toFallbackBlocks(): List<DistillBlock> =
    blocks.map { block ->
        DistillBlock(
            id = block.id,
            key = block.key,
            title = block.title,
            content = block.preview,
            enabled = block.enabled,
            orderIndex = block.orderIndex,
            origin = block.origin,
            revision = block.revision,
        )
    }

private fun collectReadableText(
    blocks: List<DistillBlock>,
    browseView: DistillBrowseView,
    showAll: Boolean,
    fallbackSummary: String,
): String {
    val selected = if (showAll) {
        blocks.filter { it.enabled && it.content.isNotBlank() }
    } else {
        when (browseView) {
            DistillBrowseView.Summary -> blocks.filter { it.enabled && it.content.isNotBlank() }
            is DistillBrowseView.BuiltInBlock -> blocks.filter { it.key == browseView.key && it.content.isNotBlank() }
            is DistillBrowseView.CustomBlock -> blocks.filter { it.id == browseView.blockId && it.content.isNotBlank() }
        }
    }
    if (selected.isEmpty()) return fallbackSummary
    return selected.joinToString("\n\n") { block ->
        if (block.title.isNotBlank()) "## ${block.title}\n${block.content}" else block.content
    }
}
