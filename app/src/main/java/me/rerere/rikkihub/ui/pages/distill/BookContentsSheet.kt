package me.rerere.rikkihub.ui.pages.distill

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.ArrowUp02
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Eye
import me.rerere.hugeicons.stroke.FloppyDisk
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillBatchMode
import me.rerere.rikkihub.data.distill.DistillEditing
import me.rerere.rikkihub.data.distill.DistillMaterial
import me.rerere.rikkihub.data.distill.DistillMaterialMatch
import me.rerere.rikkihub.data.distill.DistillMaterialMatches
import me.rerere.rikkihub.data.distill.DistillMaterialSection
import me.rerere.rikkihub.data.distill.DistillSampling
import me.rerere.rikkihub.data.distill.DistillTextRange
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.compactSheetTitle

private const val READER_CHUNK_CHARS = 30_000
private const val SEARCH_DEBOUNCE_MS = 240L

private data class ReaderHighlight(
    val start: Int,
    val end: Int,
)

private data class ReaderParagraph(
    val globalStart: Int,
    val globalEnd: Int,
    val text: String,
)

@Composable
internal fun BookContentsSheet(
    material: DistillMaterial,
    controller: BookSourceController,
    initialFocusSection: Int?,
    onOpenPdfProofread: ((materialId: String, initialPage: Int?) -> Unit)? = null,
    onOpenMarkdownRefine: ((materialId: String, mode: DistillMarkdownRefineMode) -> Unit)? = null,
    onOpenSamplingSheet: ((DistillSamplingSheetTab) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var readingSectionIndex by remember(material.id) { mutableStateOf<Int?>(null) }
    var readingHighlight by remember(material.id) { mutableStateOf<ReaderHighlight?>(null) }
    var highlightedTocIndex by remember(material.id, initialFocusSection) { mutableStateOf(initialFocusSection) }
    var searchQuery by remember(material.id) { mutableStateOf("") }
    var searchMatches by remember(material.id) { mutableStateOf<DistillMaterialMatches?>(null) }
    var searching by remember(material.id) { mutableStateOf(false) }

    val tocListState = rememberLazyListState()

    LaunchedEffect(material.id, material.sections.size) {
        val idx = readingSectionIndex
        if (idx != null && idx !in material.sections.indices) {
            readingSectionIndex = material.sections.lastIndex.takeIf { it >= 0 }
        }
    }

    LaunchedEffect(material.id, initialFocusSection) {
        if (initialFocusSection != null && initialFocusSection in material.sections.indices) {
            tocListState.scrollToItem(initialFocusSection)
        }
    }

    LaunchedEffect(material.id, material.sections.size, material.charset, searchQuery) {
        val trimmed = searchQuery.trim()
        if (trimmed.isEmpty()) {
            searchMatches = null
            searching = false
            return@LaunchedEffect
        }
        searching = true
        delay(SEARCH_DEBOUNCE_MS)
        searchMatches = if (material.textAvailable) {
            runCatching { controller.materialService.search(material.id, trimmed) }.getOrNull()
        } else {
            DistillMaterialMatches(emptyList(), truncated = false)
        }
        searching = false
    }

    ModalBottomSheet(
        onDismissRequest = {
            if (readingSectionIndex != null) {
                readingSectionIndex = null
                readingHighlight = null
                scope.launch { runCatching { sheetState.expand() } }
            } else {
                onDismiss()
            }
        },
        sheetState = sheetState,
        sheetGesturesEnabled = readingSectionIndex == null,
    ) {
        BackHandler(enabled = readingSectionIndex != null) {
            readingSectionIndex = null
            readingHighlight = null
        }

        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.92f)
                    .navigationBarsPadding()
                    .imePadding()
                    .testTag("distill_book_contents_sheet"),
            ) {
                val activeReaderIndex = readingSectionIndex
                if (activeReaderIndex != null && activeReaderIndex in material.sections.indices) {
                    BookSectionReaderView(
                        material = material,
                        sectionIndex = activeReaderIndex,
                        highlight = readingHighlight,
                        controller = controller,
                        onOpenPdfProofread = onOpenPdfProofread,
                        onOpenMarkdownRefine = onOpenMarkdownRefine,
                        onOpenSamplingSheet = onOpenSamplingSheet,
                        onBackToContents = {
                            readingSectionIndex = null
                            readingHighlight = null
                        },
                        onNavigateSection = { nextIndex ->
                            if (nextIndex in material.sections.indices) {
                                readingSectionIndex = nextIndex
                                readingHighlight = null
                            }
                        },
                    )
                } else {
                    BookTocView(
                        material = material,
                        controller = controller,
                        tocListState = tocListState,
                        highlightedTocIndex = highlightedTocIndex,
                        searchQuery = searchQuery,
                        onSearchQueryChange = {
                            searchQuery = it
                            highlightedTocIndex = null
                        },
                        searchMatches = searchMatches,
                        searching = searching,
                        onOpenPdfProofread = onOpenPdfProofread,
                        onOpenMarkdownRefine = onOpenMarkdownRefine,
                        onOpenSamplingSheet = onOpenSamplingSheet,
                        onOpenSection = { idx, highlight ->
                            highlightedTocIndex = null
                            readingSectionIndex = idx
                            readingHighlight = highlight
                        },
                        onDismiss = onDismiss,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BookTocView(
    material: DistillMaterial,
    controller: BookSourceController,
    tocListState: androidx.compose.foundation.lazy.LazyListState,
    highlightedTocIndex: Int?,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    searchMatches: DistillMaterialMatches?,
    searching: Boolean,
    onOpenPdfProofread: ((materialId: String, initialPage: Int?) -> Unit)?,
    onOpenMarkdownRefine: ((materialId: String, mode: DistillMarkdownRefineMode) -> Unit)?,
    onOpenSamplingSheet: ((DistillSamplingSheetTab) -> Unit)?,
    onOpenSection: (index: Int, highlight: ReaderHighlight?) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val sections = material.sections
    val selectedSet = controller.selectedSetFor(material)
    val subtreeEnds = remember(sections) { computeSubtreeEnds(sections) }
    val chapters = remember(sections) { chapterIndices(sections) }
    val minLevel = remember(sections) { sections.minOfOrNull { it.level } ?: 0 }
    val toggleStates = remember(sections, subtreeEnds, selectedSet) {
        computeSectionToggleStates(sections, subtreeEnds, selectedSet)
    }

    val taskSamplingActive = if (material.active) {
        isTaskSamplingActive(controller.activeMaterials)
    } else {
        material.sampling.mode != DistillSampling.MODE_FULL
    }
    val effectiveRanges = remember(material, selectedSet, taskSamplingActive, controller.selectionRevisionToken) {
        effectiveRangesForMaterial(
            material,
            selectedSet,
            taskSamplingActive = taskSamplingActive,
        )
    }
    val selectedChars = remember(effectiveRanges) {
        effectiveRanges.sumOf { it.length }
    }
    val selectedTokens = remember(material, effectiveRanges) {
        estimateTokensForRanges(material, effectiveRanges)
    }

    val trimmedQuery = searchQuery.trim()
    val matchingTitleIndices = remember(sections, trimmedQuery) {
        if (trimmedQuery.isEmpty()) {
            emptyList()
        } else {
            sections.indices.filter { idx ->
                val sec = sections[idx]
                sec.title.contains(trimmedQuery, ignoreCase = true) ||
                    (sec.title.isBlank() && sec.preview.contains(trimmedQuery, ignoreCase = true))
            }
        }
    }

    var tocMenuExpanded by remember { mutableStateOf(false) }
    val isPdf = material.format.equals("pdf", ignoreCase = true)

    Column(modifier = Modifier.fillMaxSize()) {
        // Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AppSpacing.md, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = material.title.ifBlank { material.fileName },
                    style = MaterialTheme.typography.compactSheetTitle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(
                        R.string.distill_book_selected_summary,
                        chapters.count { it in selectedSet },
                        chapters.size,
                        formatBookChars(context, selectedChars),
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (onOpenMarkdownRefine != null || (isPdf && onOpenPdfProofread != null) || onOpenSamplingSheet != null) {
                Box {
                    IconButton(
                        onClick = { tocMenuExpanded = true },
                        modifier = Modifier.size(36.dp).testTag("distill_book_toc_menu"),
                    ) {
                        Icon(
                            imageVector = HugeIcons.MoreVertical,
                            contentDescription = stringResource(R.string.more_options),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    DropdownMenu(
                        expanded = tocMenuExpanded,
                        onDismissRequest = { tocMenuExpanded = false },
                    ) {
                        if (isPdf && onOpenPdfProofread != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.distill_mat_pdf_proofread_menu)) },
                                leadingIcon = { Icon(HugeIcons.Eye, null, modifier = Modifier.size(16.dp)) },
                                onClick = {
                                    tocMenuExpanded = false
                                    onDismiss()
                                    onOpenPdfProofread(material.id, null)
                                },
                            )
                        }
                        if (onOpenMarkdownRefine != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.distill_mat_export_markdown)) },
                                leadingIcon = { Icon(HugeIcons.FloppyDisk, null, modifier = Modifier.size(16.dp)) },
                                onClick = {
                                    tocMenuExpanded = false
                                    onDismiss()
                                    onOpenMarkdownRefine(material.id, DistillMarkdownRefineMode.EXPORT)
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.distill_mat_ai_refine)) },
                                leadingIcon = { Icon(HugeIcons.Sparkles, null, modifier = Modifier.size(16.dp)) },
                                onClick = {
                                    tocMenuExpanded = false
                                    onDismiss()
                                    onOpenMarkdownRefine(material.id, DistillMarkdownRefineMode.REFINE)
                                },
                            )
                        }
                        if (onOpenSamplingSheet != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.distill_mat_sample_sheet_title)) },
                                leadingIcon = { Icon(HugeIcons.Eye, null, modifier = Modifier.size(16.dp)) },
                                onClick = {
                                    tocMenuExpanded = false
                                    onDismiss()
                                    onOpenSamplingSheet(DistillSamplingSheetTab.SAMPLES)
                                },
                            )
                        }
                    }
                }
            }
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.size(36.dp).testTag("distill_book_contents_close"),
            ) {
                Icon(
                    imageVector = HugeIcons.Cancel01,
                    contentDescription = stringResource(R.string.distill_close),
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        // Search input
        OutlinedTextField(
            value = searchQuery,
            onValueChange = onSearchQueryChange,
            placeholder = { Text(stringResource(R.string.distill_book_search_hint)) },
            leadingIcon = {
                Icon(HugeIcons.Search01, null, modifier = Modifier.size(16.dp))
            },
            trailingIcon = if (searchQuery.isNotEmpty()) {
                {
                    IconButton(
                        onClick = { onSearchQueryChange("") },
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = stringResource(R.string.setting_page_search_clear),
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            } else null,
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AppSpacing.md, vertical = 4.dp)
                .testTag("distill_book_search_input"),
        )

        // Quick selection actions + live token usage
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AppSpacing.md, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                CliChoiceChip(
                    label = stringResource(R.string.distill_book_select_all),
                    selected = false,
                    onClick = { controller.selectAll(material) },
                    modifier = Modifier.testTag("distill_book_select_all"),
                )
                CliChoiceChip(
                    label = stringResource(R.string.distill_book_select_body),
                    selected = false,
                    onClick = { controller.selectBodyOnly(material) },
                    modifier = Modifier.testTag("distill_book_select_body"),
                )
                CliChoiceChip(
                    label = stringResource(R.string.distill_book_select_none),
                    selected = false,
                    onClick = { controller.selectNone(material) },
                    modifier = Modifier.testTag("distill_book_select_none"),
                )
            }
            if (material.active) {
                val batchOptions = controller.effectiveBatchOptions()
                val estimatedManualBatches = remember(sections, selectedSet, effectiveRanges, batchOptions) {
                    if (batchOptions.mode == DistillBatchMode.MANUAL) {
                        estimateManualBatchCount(
                            sections = sections,
                            selectedIndices = selectedSet,
                            maxTokens = batchOptions.tokensPerBatch,
                            maxChapters = batchOptions.chaptersPerBatch,
                            effectiveRanges = effectiveRanges,
                        )
                    } else {
                        null
                    }
                }
                BookUsageLine(
                    selectedTokens = selectedTokens,
                    capacity = controller.capacity,
                    batchOptions = batchOptions,
                    estimatedManualBatches = estimatedManualBatches,
                )
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

        if (trimmedQuery.isEmpty()) {
            LazyColumn(
                state = tocListState,
                contentPadding = PaddingValues(vertical = 4.dp),
                modifier = Modifier.weight(1f).fillMaxWidth().testTag("distill_book_toc_list"),
            ) {
                itemsIndexed(
                    items = sections,
                    key = { index, _ -> index },
                ) { index, section ->
                    BookTocRow(
                        index = index,
                        section = section,
                        charLength = sections[subtreeEnds[index]].end - section.start,
                        depth = (section.level - minLevel).coerceIn(0, 4),
                        toggleState = toggleStates[index],
                        highlighted = highlightedTocIndex == index,
                        onToggle = { controller.toggleSection(material, index) },
                        onOpen = { onOpenSection(index, null) },
                    )
                }
            }
        } else {
            val bodyMatches = searchMatches?.matches.orEmpty()
            val bodyTruncated = searchMatches?.truncated == true
            LazyColumn(
                contentPadding = PaddingValues(vertical = 4.dp),
                modifier = Modifier.weight(1f).fillMaxWidth().testTag("distill_book_search_results"),
            ) {
                if (matchingTitleIndices.isNotEmpty()) {
                    item(key = "title_header") {
                        Text(
                            text = stringResource(R.string.distill_book_search_chapters_header, matchingTitleIndices.size),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = AppSpacing.md, vertical = 6.dp),
                        )
                    }
                    items(
                        items = matchingTitleIndices,
                        key = { idx -> "title_$idx" },
                    ) { idx ->
                        val section = sections[idx]
                        BookTocRow(
                            index = idx,
                            section = section,
                            charLength = sections[subtreeEnds[idx]].end - section.start,
                            depth = (section.level - minLevel).coerceIn(0, 4),
                            toggleState = toggleStates[idx],
                            highlighted = false,
                            onToggle = { controller.toggleSection(material, idx) },
                            onOpen = { onOpenSection(idx, null) },
                        )
                    }
                }

                if (searching) {
                    item(key = "searching_indicator") {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(16.dp),
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        }
                    }
                } else if (bodyMatches.isNotEmpty()) {
                    item(key = "body_header") {
                        val headerText = if (bodyTruncated) {
                            stringResource(R.string.distill_book_search_matches_truncated, bodyMatches.size)
                        } else {
                            stringResource(R.string.distill_book_search_matches_header, bodyMatches.size)
                        }
                        Text(
                            text = headerText,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = AppSpacing.md, vertical = 6.dp),
                        )
                    }
                    itemsIndexed(
                        items = bodyMatches,
                        key = { i, match -> "match_${i}_${match.start}" },
                    ) { _, match ->
                        BookSearchMatchRow(
                            match = match,
                            sectionLabel = sectionDisplayName(context, sections, match.section),
                            onClick = {
                                onOpenSection(match.section, ReaderHighlight(match.start, match.end))
                            },
                        )
                    }
                } else if (matchingTitleIndices.isEmpty()) {
                    item(key = "search_empty") {
                        Text(
                            text = stringResource(R.string.distill_book_search_empty),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = AppSpacing.md, vertical = 16.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BookTocRow(
    index: Int,
    section: DistillMaterialSection,
    charLength: Int,
    depth: Int,
    toggleState: ToggleableState,
    highlighted: Boolean,
    onToggle: () -> Unit,
    onOpen: () -> Unit,
) {
    val context = LocalContext.current
    val hasTitle = section.title.isNotBlank()
    val hasPreview = section.preview.isNotBlank()
    val displayTitle = when {
        hasTitle -> section.title
        hasPreview -> section.preview
        else -> stringResource(R.string.distill_book_section_fallback, index + 1)
    }
    val charText = formatBookChars(context, charLength)
    val toggleCd = stringResource(R.string.distill_book_toggle_section_cd, displayTitle)
    val bgColor = if (highlighted) {
        MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f)
    } else {
        Color.Transparent
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(bgColor)
            .padding(
                start = 8.dp + (depth * 16).dp,
                end = AppSpacing.md,
                top = 4.dp,
                bottom = 4.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        BookTriStateCheckbox(
            state = toggleState,
            onClick = onToggle,
            contentDescriptionLabel = toggleCd,
            modifier = Modifier.testTag("distill_book_toc_check_$index"),
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .clip(MaterialTheme.shapes.extraSmall)
                .clickable(onClick = onOpen)
                .padding(horizontal = 4.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = displayTitle,
                style = MaterialTheme.typography.bodyMedium,
                color = if (hasTitle) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (section.supplement) {
                Text(
                    text = stringResource(R.string.distill_book_supplement_badge),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Text(
            text = charText,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun BookSearchMatchRow(
    match: DistillMaterialMatch,
    sectionLabel: String,
    onClick: () -> Unit,
) {
    val highlightBg = MaterialTheme.colorScheme.primaryContainer
    val highlightFg = MaterialTheme.colorScheme.onPrimaryContainer
    val matchLen = (match.end - match.start).coerceAtLeast(0)
    val snippetText = remember(match.snippet, match.snippetStart, matchLen, highlightBg, highlightFg) {
        val start = match.snippetStart.coerceIn(0, match.snippet.length)
        val end = (start + matchLen).coerceIn(start, match.snippet.length)
        buildAnnotatedString {
            append(match.snippet, 0, start)
            if (end > start) {
                withStyle(
                    SpanStyle(
                        background = highlightBg,
                        color = highlightFg,
                        fontWeight = FontWeight.SemiBold,
                    ),
                ) {
                    append(match.snippet, start, end)
                }
            }
            append(match.snippet, end, match.snippet.length)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = AppSpacing.md, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(
            text = sectionLabel,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = snippetText,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
    HorizontalDivider(
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
        modifier = Modifier.padding(horizontal = AppSpacing.md),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BookSectionReaderView(
    material: DistillMaterial,
    sectionIndex: Int,
    highlight: ReaderHighlight?,
    controller: BookSourceController,
    onOpenPdfProofread: ((materialId: String, initialPage: Int?) -> Unit)?,
    onOpenMarkdownRefine: ((materialId: String, mode: DistillMarkdownRefineMode) -> Unit)?,
    onOpenSamplingSheet: ((DistillSamplingSheetTab) -> Unit)?,
    onBackToContents: () -> Unit,
    onNavigateSection: (Int) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val section = material.sections[sectionIndex]
    val selectedSet = controller.selectedSetFor(material)
    val subtreeEnds = remember(material.sections) { computeSubtreeEnds(material.sections) }
    val toggleStates = remember(material.sections, subtreeEnds, selectedSet) {
        computeSectionToggleStates(material.sections, subtreeEnds, selectedSet)
    }
    val currentToggleState = toggleStates[sectionIndex]
    val isPdf = material.format.equals("pdf", ignoreCase = true)

    val displayTitle = remember(material.sections, sectionIndex) {
        sectionDisplayName(context, material.sections, sectionIndex)
    }
    val charLen = (section.end - section.start).coerceAtLeast(0)
    val readerListState = rememberLazyListState()

    var loadedText by remember(material.id, section.start, section.end, material.charset, material.textAvailable) {
        mutableStateOf("")
    }
    var loadedEndOffset by remember(material.id, section.start, section.end, material.charset, material.textAvailable) {
        mutableIntStateOf(section.start)
    }
    var paragraphs by remember(material.id, section.start, section.end, material.charset, material.textAvailable) {
        mutableStateOf<List<ReaderParagraph>>(emptyList())
    }
    var loadingChunk by remember(material.id, section.start, section.end, material.charset, material.textAvailable) {
        mutableStateOf(false)
    }
    var initialScrollApplied by remember(material.id, section.start, section.end, highlight) {
        mutableStateOf(false)
    }

    var exactSelectMode by remember(material.id, sectionIndex) { mutableStateOf(false) }
    var exactFieldValue by remember(material.id, sectionIndex) { mutableStateOf(TextFieldValue("")) }

    var menuExpanded by remember { mutableStateOf(false) }
    var showRenamePanel by remember { mutableStateOf(false) }
    var actionTarget by remember { mutableStateOf<ReaderParagraph?>(null) }
    var splitTarget by remember { mutableStateOf<ReaderParagraph?>(null) }
    var splitTitle by remember(splitTarget) { mutableStateOf("") }

    BackHandler(enabled = showRenamePanel || splitTarget != null || actionTarget != null) {
        when {
            showRenamePanel -> showRenamePanel = false
            splitTarget != null -> splitTarget = null
            actionTarget != null -> actionTarget = null
        }
    }

    suspend fun loadMoreTo(targetEnd: Int) {
        if (!material.textAvailable || section.start >= section.end) return
        val clampedTarget = targetEnd.coerceAtMost(section.end)
        if (clampedTarget <= loadedEndOffset) return
        loadingChunk = true
        try {
            val chunk = controller.materialService.readText(material.id, loadedEndOffset, clampedTarget)
            if (chunk != null) {
                val nextText = loadedText + chunk
                val parsed = withContext(Dispatchers.Default) {
                    parseReaderParagraphs(nextText, section.start)
                }
                loadedText = nextText
                loadedEndOffset = clampedTarget
                paragraphs = parsed
                exactFieldValue = TextFieldValue(
                    text = nextText,
                    selection = TextRange(
                        exactFieldValue.selection.start.coerceIn(0, nextText.length),
                        exactFieldValue.selection.end.coerceIn(0, nextText.length),
                    ),
                )
            }
        } finally {
            loadingChunk = false
        }
    }

    LaunchedEffect(material.id, section.start, section.end, material.charset, material.textAvailable, highlight) {
        loadedText = ""
        loadedEndOffset = section.start
        paragraphs = emptyList()
        exactFieldValue = TextFieldValue("")
        if (!material.textAvailable || section.start >= section.end) return@LaunchedEffect
        val initialTarget = if (highlight != null && highlight.start >= section.start && highlight.start < section.end) {
            minOf(section.end, maxOf(section.start + READER_CHUNK_CHARS, highlight.end + 2_000))
        } else {
            minOf(section.end, section.start + READER_CHUNK_CHARS)
        }
        loadMoreTo(initialTarget)
    }

    LaunchedEffect(paragraphs, highlight, initialScrollApplied) {
        if (initialScrollApplied || highlight == null || paragraphs.isEmpty()) return@LaunchedEffect
        val targetIdx = paragraphs.indexOfFirst { p ->
            p.globalStart < highlight.end && p.globalEnd > highlight.start
        }
        if (targetIdx >= 0) {
            initialScrollApplied = true
            readerListState.scrollToItem(targetIdx)
        }
    }

    val isBusy = controller.busyMaterialId == material.id
    val remainingChars = (section.end - loadedEndOffset).coerceAtLeast(0)
    val sectionSampleRanges = remember(material.sampling, section.start, section.end) {
        if (material.sampling.mode == "full") {
            emptyList()
        } else {
            material.sampling.ranges.filter { it.start < section.end && it.end > section.start }
        }
    }
    val sectionExcludedRanges = remember(material.excluded, section.start, section.end) {
        material.excluded.filter { it.start < section.end && it.end > section.start }
    }

    fun resolveExactSelectedGlobalRange(): DistillTextRange? {
        val sel = exactFieldValue.selection
        if (sel.collapsed || loadedText.isEmpty()) return null
        val localStart = DistillEditing.snapSurrogateOffset(loadedText, sel.min, biasForward = false)
        val localEnd = DistillEditing.snapSurrogateOffset(loadedText, sel.max, biasForward = true)
        if (localEnd <= localStart) return null
        return DistillTextRange(section.start + localStart, section.start + localEnd)
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Reader top bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IconButton(
                onClick = onBackToContents,
                modifier = Modifier.size(36.dp).testTag("distill_book_reader_back"),
            ) {
                Icon(
                    imageVector = HugeIcons.ArrowLeft01,
                    contentDescription = stringResource(R.string.distill_book_back_to_contents_cd),
                    modifier = Modifier.size(18.dp),
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = displayTitle,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "${sectionIndex + 1} / ${material.sections.size} · ${formatBookChars(context, charLen)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (material.textAvailable && loadedText.isNotEmpty()) {
                CliChoiceChip(
                    label = stringResource(
                        if (exactSelectMode) R.string.distill_mat_reader_exit_select
                        else R.string.distill_mat_reader_exact_select,
                    ),
                    selected = exactSelectMode,
                    enabled = !isBusy,
                    onClick = {
                        exactSelectMode = !exactSelectMode
                        if (exactSelectMode) {
                            exactFieldValue = TextFieldValue(loadedText, TextRange.Zero)
                        }
                    },
                    modifier = Modifier.testTag("distill_book_reader_exact_select_toggle"),
                )
            }
            Box {
                IconButton(
                    onClick = { menuExpanded = true },
                    enabled = !isBusy,
                    modifier = Modifier.size(36.dp).testTag("distill_book_reader_menu"),
                ) {
                    Icon(
                        imageVector = HugeIcons.MoreVertical,
                        contentDescription = stringResource(R.string.more_options),
                        modifier = Modifier.size(18.dp),
                    )
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.distill_book_rename_section)) },
                        leadingIcon = { Icon(HugeIcons.PencilEdit01, null, modifier = Modifier.size(16.dp)) },
                        onClick = {
                            menuExpanded = false
                            actionTarget = null
                            splitTarget = null
                            showRenamePanel = true
                        },
                    )
                    if (sectionIndex > 0) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.distill_book_merge_up)) },
                            leadingIcon = { Icon(HugeIcons.ArrowUp02, null, modifier = Modifier.size(16.dp)) },
                            onClick = {
                                menuExpanded = false
                                scope.launch {
                                    val updated = controller.mergeSectionUp(material.id, sectionIndex)
                                    if (updated != null) {
                                        onNavigateSection((sectionIndex - 1).coerceAtLeast(0))
                                    }
                                }
                            },
                        )
                    }
                    if (isPdf && onOpenPdfProofread != null) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.distill_mat_pdf_proofread_menu)) },
                            leadingIcon = { Icon(HugeIcons.Eye, null, modifier = Modifier.size(16.dp)) },
                            onClick = {
                                menuExpanded = false
                                onOpenPdfProofread(material.id, null)
                            },
                        )
                    }
                    if (onOpenMarkdownRefine != null) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.distill_mat_export_markdown)) },
                            leadingIcon = { Icon(HugeIcons.FloppyDisk, null, modifier = Modifier.size(16.dp)) },
                            onClick = {
                                menuExpanded = false
                                onOpenMarkdownRefine(material.id, DistillMarkdownRefineMode.EXPORT)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.distill_mat_ai_refine)) },
                            leadingIcon = { Icon(HugeIcons.Sparkles, null, modifier = Modifier.size(16.dp)) },
                            onClick = {
                                menuExpanded = false
                                onOpenMarkdownRefine(material.id, DistillMarkdownRefineMode.REFINE)
                            },
                        )
                    }
                    if (onOpenSamplingSheet != null) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.distill_mat_sample_sheet_title)) },
                            leadingIcon = { Icon(HugeIcons.Eye, null, modifier = Modifier.size(16.dp)) },
                            onClick = {
                                menuExpanded = false
                                onOpenSamplingSheet(DistillSamplingSheetTab.SAMPLES)
                            },
                        )
                    }
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

        if (showRenamePanel) {
            BookRenameContent(
                titleRes = R.string.distill_book_rename_section,
                labelRes = R.string.distill_book_rename_section_hint,
                initialValue = section.title,
                allowBlank = true,
                onConfirm = { nextTitle ->
                    showRenamePanel = false
                    scope.launch {
                        controller.renameSection(material.id, sectionIndex, nextTitle)
                    }
                },
                onDismiss = { showRenamePanel = false },
                modifier = Modifier.padding(AppSpacing.md),
            )
            return@Column
        }

        // Body paragraphs or exact UTF-16 selection buffer
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when {
                !material.textAvailable -> {
                    Text(
                        text = stringResource(R.string.distill_book_text_unavailable),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(AppSpacing.md),
                    )
                }
                section.start >= section.end -> {
                    Text(
                        text = stringResource(R.string.distill_book_empty_section_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(AppSpacing.md),
                    )
                }
                loadingChunk && paragraphs.isEmpty() -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                    }
                }
                exactSelectMode -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = AppSpacing.md, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_mat_reader_exact_hint),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        // Read-only BasicTextField preserves exact UTF-16 selection handles across paragraphs without IME.
                        BasicTextField(
                            value = exactFieldValue,
                            onValueChange = { next ->
                                exactFieldValue = exactFieldValue.copy(selection = next.selection)
                            },
                            readOnly = true,
                            textStyle = MaterialTheme.typography.bodyMedium.copy(
                                color = MaterialTheme.colorScheme.onSurface,
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("distill_book_reader_exact_field"),
                        )
                        if (remainingChars > 0) {
                            Box(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                OutlinedButton(
                                    onClick = {
                                        scope.launch {
                                            loadMoreTo(loadedEndOffset + READER_CHUNK_CHARS)
                                        }
                                    },
                                ) {
                                    Text(
                                        text = stringResource(
                                            R.string.distill_book_load_more,
                                            formatBookChars(context, remainingChars),
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }
                else -> {
                    val highlightBg = MaterialTheme.colorScheme.primaryContainer
                    val highlightFg = MaterialTheme.colorScheme.onPrimaryContainer
                    val sampleBg = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f)
                    val sampleFg = MaterialTheme.colorScheme.onSecondaryContainer
                    val excludedBg = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
                    val excludedFg = MaterialTheme.colorScheme.onSurfaceVariant

                    LazyColumn(
                        state = readerListState,
                        contentPadding = PaddingValues(horizontal = AppSpacing.md, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxSize().testTag("distill_book_reader_body"),
                    ) {
                        itemsIndexed(
                            items = paragraphs,
                            key = { _, p -> p.globalStart },
                        ) { _, paragraph ->
                            val isSelectedPara = actionTarget?.globalStart == paragraph.globalStart ||
                                splitTarget?.globalStart == paragraph.globalStart
                            val annotated = remember(
                                paragraph,
                                highlight,
                                sectionSampleRanges,
                                sectionExcludedRanges,
                                highlightBg,
                                highlightFg,
                                sampleBg,
                                sampleFg,
                                excludedBg,
                                excludedFg,
                            ) {
                                buildParagraphAnnotatedText(
                                    paragraph = paragraph,
                                    highlight = highlight,
                                    sampleRanges = sectionSampleRanges,
                                    excludedRanges = sectionExcludedRanges,
                                    highlightStyle = SpanStyle(
                                        background = highlightBg,
                                        color = highlightFg,
                                        fontWeight = FontWeight.SemiBold,
                                    ),
                                    sampleStyle = SpanStyle(
                                        background = sampleBg,
                                        color = sampleFg,
                                    ),
                                    excludedStyle = SpanStyle(
                                        background = excludedBg,
                                        color = excludedFg,
                                        textDecoration = TextDecoration.LineThrough,
                                    ),
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(MaterialTheme.shapes.extraSmall)
                                    .background(
                                        if (isSelectedPara) {
                                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.28f)
                                        } else {
                                            Color.Transparent
                                        },
                                    )
                                    .then(
                                        if (!isBusy) {
                                            Modifier.clickable(
                                                onClickLabel = stringResource(R.string.distill_mat_reader_para_actions_title),
                                                onClick = {
                                                    splitTarget = null
                                                    actionTarget = if (actionTarget?.globalStart == paragraph.globalStart) {
                                                        null
                                                    } else {
                                                        paragraph
                                                    }
                                                },
                                            )
                                        } else Modifier,
                                    )
                                    .padding(horizontal = if (isSelectedPara) 6.dp else 0.dp, vertical = 3.dp),
                            ) {
                                if (annotated != null) {
                                    Text(
                                        text = annotated,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                } else {
                                    Text(
                                        text = paragraph.text,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                            }
                        }

                        if (remainingChars > 0) {
                            item(key = "load_more") {
                                Box(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (loadingChunk) {
                                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                                    } else {
                                        OutlinedButton(
                                            onClick = {
                                                scope.launch {
                                                    loadMoreTo(loadedEndOffset + READER_CHUNK_CHARS)
                                                }
                                            },
                                            modifier = Modifier.testTag("distill_book_reader_load_more"),
                                        ) {
                                            Text(
                                                text = stringResource(
                                                    R.string.distill_book_load_more,
                                                    formatBookChars(context, remainingChars),
                                                ),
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

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

        val activeSplitTarget = splitTarget
        val activeActionTarget = actionTarget
        if (activeSplitTarget != null) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .padding(horizontal = AppSpacing.md, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = stringResource(R.string.distill_book_split_here),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    IconButton(
                        onClick = { splitTarget = null },
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = stringResource(R.string.distill_cancel),
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
                Text(
                    text = activeSplitTarget.text,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                OutlinedTextField(
                    value = splitTitle,
                    onValueChange = { splitTitle = it },
                    label = { Text(stringResource(R.string.distill_book_split_title_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("distill_book_split_title_input"),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = { splitTarget = null }) {
                        Text(stringResource(R.string.distill_cancel))
                    }
                    Button(
                        onClick = {
                            val targetOffset = activeSplitTarget.globalStart
                            val newTitle = splitTitle.trim()
                            splitTarget = null
                            scope.launch {
                                val updated = controller.splitSection(material.id, targetOffset, newTitle)
                                if (updated != null && sectionIndex + 1 in updated.sections.indices) {
                                    onNavigateSection(sectionIndex + 1)
                                }
                            }
                        },
                        enabled = !isBusy,
                        modifier = Modifier
                            .padding(start = 8.dp)
                            .testTag("distill_book_split_confirm"),
                    ) {
                        Text(stringResource(R.string.distill_book_split_confirm))
                    }
                }
            }
        } else if (activeActionTarget != null) {
            val canSplit = activeActionTarget.globalStart > section.start && activeActionTarget.globalStart < section.end
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .padding(horizontal = AppSpacing.md, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = activeActionTarget.text,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(
                        onClick = { actionTarget = null },
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = stringResource(R.string.distill_cancel),
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OutlinedButton(
                        onClick = {
                            val target = activeActionTarget
                            actionTarget = null
                            val localStart = (target.globalStart - section.start).coerceIn(0, loadedText.length)
                            val localEnd = (target.globalEnd - section.start).coerceIn(localStart, loadedText.length)
                            exactFieldValue = TextFieldValue(
                                text = loadedText,
                                selection = TextRange(localStart, localEnd),
                            )
                            exactSelectMode = true
                        },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("distill_para_action_exact"),
                    ) {
                        Text(stringResource(R.string.distill_mat_reader_para_exact_select))
                    }
                    OutlinedButton(
                        onClick = {
                            val target = activeActionTarget
                            actionTarget = null
                            scope.launch {
                                controller.addManualSampleRange(
                                    material.id,
                                    DistillTextRange(target.globalStart, target.globalEnd),
                                )
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("distill_para_action_sample"),
                    ) {
                        Text(stringResource(R.string.distill_mat_reader_para_add_sample))
                    }
                    OutlinedButton(
                        onClick = {
                            val target = activeActionTarget
                            actionTarget = null
                            scope.launch {
                                controller.addExcludedRange(
                                    material.id,
                                    DistillTextRange(target.globalStart, target.globalEnd),
                                )
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("distill_para_action_exclude"),
                    ) {
                        Text(stringResource(R.string.distill_mat_reader_para_exclude))
                    }
                    if (canSplit) {
                        OutlinedButton(
                            onClick = {
                                val target = activeActionTarget
                                actionTarget = null
                                splitTarget = target
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            modifier = Modifier.testTag("distill_para_action_split"),
                        ) {
                            Text(stringResource(R.string.distill_book_split_here))
                        }
                    }
                }
            }
        } else if (exactSelectMode) {
            val selLen = if (exactFieldValue.selection.collapsed) 0 else (exactFieldValue.selection.max - exactFieldValue.selection.min)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AppSpacing.sm, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = {
                        val range = resolveExactSelectedGlobalRange() ?: return@Button
                        scope.launch {
                            controller.addManualSampleRange(material.id, range)
                            exactFieldValue = exactFieldValue.copy(selection = TextRange.Zero)
                        }
                    },
                    enabled = selLen > 0 && !isBusy,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    modifier = Modifier.weight(1f).testTag("distill_book_reader_add_sample"),
                ) {
                    Text(
                        text = if (selLen > 0) {
                            stringResource(R.string.distill_mat_reader_add_sample_count, selLen)
                        } else {
                            stringResource(R.string.distill_mat_reader_add_sample)
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                OutlinedButton(
                    onClick = {
                        val range = resolveExactSelectedGlobalRange() ?: return@OutlinedButton
                        scope.launch {
                            controller.addExcludedRange(material.id, range)
                            exactFieldValue = exactFieldValue.copy(selection = TextRange.Zero)
                        }
                    },
                    enabled = selLen > 0 && !isBusy,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    modifier = Modifier.weight(1f).testTag("distill_book_reader_exclude_sel"),
                ) {
                    Text(
                        text = if (selLen > 0) {
                            stringResource(R.string.distill_mat_reader_exclude_sel_count, selLen)
                        } else {
                            stringResource(R.string.distill_mat_reader_exclude_sel)
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        } else {
            // Bottom bar: Prev / Checkbox / Next (fits 360dp cleanly)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AppSpacing.sm, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                TextButton(
                    onClick = { onNavigateSection(sectionIndex - 1) },
                    enabled = sectionIndex > 0,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    modifier = Modifier.testTag("distill_book_reader_prev"),
                ) {
                    Icon(HugeIcons.ArrowLeft01, null, modifier = Modifier.size(15.dp))
                    Text(
                        text = stringResource(R.string.distill_book_prev_section),
                        maxLines = 1,
                        modifier = Modifier.padding(start = 2.dp),
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier
                        .clip(MaterialTheme.shapes.small)
                        .clickable { controller.toggleSection(material, sectionIndex) }
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    BookTriStateCheckbox(
                        state = currentToggleState,
                        onClick = { controller.toggleSection(material, sectionIndex) },
                        contentDescriptionLabel = stringResource(R.string.distill_book_toggle_section_cd, displayTitle),
                        modifier = Modifier.testTag("distill_book_reader_check"),
                    )
                    Text(
                        text = stringResource(R.string.distill_book_select_section),
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                    )
                }

                TextButton(
                    onClick = { onNavigateSection(sectionIndex + 1) },
                    enabled = sectionIndex < material.sections.lastIndex,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    modifier = Modifier.testTag("distill_book_reader_next"),
                ) {
                    Text(
                        text = stringResource(R.string.distill_book_next_section),
                        maxLines = 1,
                        modifier = Modifier.padding(end = 2.dp),
                    )
                    Icon(HugeIcons.ArrowRight01, null, modifier = Modifier.size(15.dp))
                }
            }
        }
    }
}

private fun buildParagraphAnnotatedText(
    paragraph: ReaderParagraph,
    highlight: ReaderHighlight?,
    sampleRanges: List<DistillTextRange>,
    excludedRanges: List<DistillTextRange>,
    highlightStyle: SpanStyle,
    sampleStyle: SpanStyle,
    excludedStyle: SpanStyle,
): androidx.compose.ui.text.AnnotatedString? {
    val hasHighlight = highlight != null && paragraph.globalEnd > highlight.start && paragraph.globalStart < highlight.end
    val hasSample = sampleRanges.any { paragraph.globalEnd > it.start && paragraph.globalStart < it.end }
    val hasExcluded = excludedRanges.any { paragraph.globalEnd > it.start && paragraph.globalStart < it.end }
    if (!hasHighlight && !hasSample && !hasExcluded) return null

    return buildAnnotatedString {
        append(paragraph.text)
        for (r in sampleRanges) {
            val s = (r.start - paragraph.globalStart).coerceIn(0, paragraph.text.length)
            val e = (r.end - paragraph.globalStart).coerceIn(s, paragraph.text.length)
            if (e > s) addStyle(sampleStyle, s, e)
        }
        for (r in excludedRanges) {
            val s = (r.start - paragraph.globalStart).coerceIn(0, paragraph.text.length)
            val e = (r.end - paragraph.globalStart).coerceIn(s, paragraph.text.length)
            if (e > s) addStyle(excludedStyle, s, e)
        }
        if (highlight != null) {
            val s = (highlight.start - paragraph.globalStart).coerceIn(0, paragraph.text.length)
            val e = (highlight.end - paragraph.globalStart).coerceIn(s, paragraph.text.length)
            if (e > s) addStyle(highlightStyle, s, e)
        }
    }
}

private fun parseReaderParagraphs(text: String, sectionStart: Int): List<ReaderParagraph> {
    if (text.isEmpty()) return emptyList()
    val result = ArrayList<ReaderParagraph>()
    var lineStart = 0
    val len = text.length
    while (lineStart < len) {
        var lineEnd = text.indexOf('\n', lineStart)
        if (lineEnd < 0) lineEnd = len
        val contentEnd = if (lineEnd > lineStart && text[lineEnd - 1] == '\r') lineEnd - 1 else lineEnd
        var trimmedStart = lineStart
        while (trimmedStart < contentEnd && text[trimmedStart].isWhitespace()) trimmedStart++
        if (trimmedStart < contentEnd) {
            result.add(
                ReaderParagraph(
                    globalStart = sectionStart + lineStart,
                    globalEnd = sectionStart + contentEnd,
                    text = text.substring(lineStart, contentEnd),
                ),
            )
        }
        lineStart = lineEnd + 1
    }
    return result
}
