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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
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
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillBatchMode
import me.rerere.rikkihub.data.distill.DistillMaterial
import me.rerere.rikkihub.data.distill.DistillMaterialMatch
import me.rerere.rikkihub.data.distill.DistillMaterialMatches
import me.rerere.rikkihub.data.distill.DistillMaterialSection
import me.rerere.rikkihub.ui.components.ui.AlertDialog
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

    val selectedChars = remember(sections, selectedSet) {
        sections.withIndex().sumOf { (idx, sec) ->
            if (idx in selectedSet) (sec.end - sec.start).coerceAtLeast(0) else 0
        }
    }
    val selectedTokens = remember(sections, selectedSet) {
        sections.withIndex().sumOf { (idx, sec) ->
            if (idx in selectedSet) sec.tokens else 0
        }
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
                        modifier = Modifier.size(32.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = stringResource(R.string.setting_page_search_clear),
                            modifier = Modifier.size(15.dp),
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
                val estimatedManualBatches = remember(sections, selectedSet, batchOptions) {
                    if (batchOptions.mode == DistillBatchMode.MANUAL) {
                        estimateManualBatchCount(
                            sections = sections,
                            selectedIndices = selectedSet,
                            maxTokens = batchOptions.tokensPerBatch,
                            maxChapters = batchOptions.chaptersPerBatch,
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

@Composable
private fun BookSectionReaderView(
    material: DistillMaterial,
    sectionIndex: Int,
    highlight: ReaderHighlight?,
    controller: BookSourceController,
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

    var menuExpanded by remember { mutableStateOf(false) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var splitTarget by remember { mutableStateOf<ReaderParagraph?>(null) }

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
            }
        } finally {
            loadingChunk = false
        }
    }

    LaunchedEffect(material.id, section.start, section.end, material.charset, material.textAvailable, highlight) {
        loadedText = ""
        loadedEndOffset = section.start
        paragraphs = emptyList()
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
                            showRenameDialog = true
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
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

        // Body paragraphs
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
                else -> {
                    val highlightBg = MaterialTheme.colorScheme.primaryContainer
                    val highlightFg = MaterialTheme.colorScheme.onPrimaryContainer
                    LazyColumn(
                        state = readerListState,
                        contentPadding = PaddingValues(horizontal = AppSpacing.md, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxSize().testTag("distill_book_reader_body"),
                    ) {
                        if (paragraphs.size > 1) {
                            item(key = "split_hint") {
                                Text(
                                    text = stringResource(R.string.distill_book_tap_paragraph_hint),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        itemsIndexed(
                            items = paragraphs,
                            key = { _, p -> p.globalStart },
                        ) { _, paragraph ->
                            val canSplit = paragraph.globalStart > section.start && paragraph.globalStart < section.end
                            val annotated = remember(paragraph, highlight, highlightBg, highlightFg) {
                                if (highlight == null ||
                                    paragraph.globalEnd <= highlight.start ||
                                    paragraph.globalStart >= highlight.end
                                ) {
                                    null
                                } else {
                                    val localStart = (highlight.start - paragraph.globalStart).coerceIn(0, paragraph.text.length)
                                    val localEnd = (highlight.end - paragraph.globalStart).coerceIn(localStart, paragraph.text.length)
                                    buildAnnotatedString {
                                        append(paragraph.text, 0, localStart)
                                        withStyle(
                                            SpanStyle(
                                                background = highlightBg,
                                                color = highlightFg,
                                                fontWeight = FontWeight.SemiBold,
                                            ),
                                        ) {
                                            append(paragraph.text, localStart, localEnd)
                                        }
                                        append(paragraph.text, localEnd, paragraph.text.length)
                                    }
                                }
                            }
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(MaterialTheme.shapes.extraSmall)
                                    .then(
                                        if (canSplit && !isBusy) {
                                            Modifier.clickable(
                                                onClickLabel = stringResource(R.string.distill_book_split_here),
                                                onClick = { splitTarget = paragraph },
                                            )
                                        } else Modifier,
                                    )
                                    .padding(vertical = 2.dp),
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

    if (showRenameDialog) {
        BookRenameDialog(
            titleRes = R.string.distill_book_rename_section,
            labelRes = R.string.distill_book_rename_section_hint,
            initialValue = section.title,
            allowBlank = true,
            onConfirm = { nextTitle ->
                showRenameDialog = false
                scope.launch {
                    controller.renameSection(material.id, sectionIndex, nextTitle)
                }
            },
            onDismiss = { showRenameDialog = false },
        )
    }

    splitTarget?.let { target ->
        BookSplitChapterDialog(
            paragraphPreview = target.text,
            onConfirm = { newTitle ->
                splitTarget = null
                scope.launch {
                    val updated = controller.splitSection(material.id, target.globalStart, newTitle)
                    if (updated != null && sectionIndex + 1 in updated.sections.indices) {
                        onNavigateSection(sectionIndex + 1)
                    }
                }
            },
            onDismiss = { splitTarget = null },
        )
    }
}

@Composable
private fun BookSplitChapterDialog(
    paragraphPreview: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var title by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.distill_book_split_here)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = paragraphPreview,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(8.dp),
                    )
                }
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text(stringResource(R.string.distill_book_split_title_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("distill_book_split_title_input"),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(title.trim()) },
                modifier = Modifier.testTag("distill_book_split_confirm"),
            ) {
                Text(stringResource(R.string.distill_book_split_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.distill_cancel))
            }
        },
    )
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
