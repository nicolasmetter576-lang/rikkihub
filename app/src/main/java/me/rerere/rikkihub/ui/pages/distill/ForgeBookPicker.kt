package me.rerere.rikkihub.ui.pages.distill

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.document.book.BookReadException
import me.rerere.document.book.BookReadFailure
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.BookOpen01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Eye
import me.rerere.hugeicons.stroke.FileImport
import me.rerere.hugeicons.stroke.Search01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillTextRange
import me.rerere.rikkihub.data.distill.ForgeBook
import me.rerere.rikkihub.data.distill.ForgeBookCache
import me.rerere.rikkihub.data.distill.ForgeBookIssue
import me.rerere.rikkihub.data.distill.ForgeBookSection
import me.rerere.rikkihub.data.distill.ForgeSource
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.SegmentedButton
import me.rerere.rikkihub.ui.components.ui.SingleChoiceSegmentedButtonRow
import me.rerere.rikkihub.ui.components.ui.segmentShape
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.LocalDesign
import androidx.compose.ui.unit.sp

private const val FORGE_BOOK_PREVIEW_SEGMENT_CHARS = 20_000

private enum class ForgeBookSheetTab { CHAPTERS, PREVIEW }

@Composable
internal fun rememberForgeBookPickerLauncher(
    onPicked: (ForgeSource) -> Unit,
): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val latestOnPicked by rememberUpdatedState(onPicked)
    val cache = remember(context) { ForgeBookCache(context.applicationContext) }

    var sheetOpen by remember { mutableStateOf(false) }
    var parsingFileName by remember { mutableStateOf<String?>(null) }
    var redecoding by remember { mutableStateOf(false) }
    var building by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var book by remember { mutableStateOf<ForgeBook?>(null) }
    var titleInput by remember { mutableStateOf("") }
    var selectedIndices by remember { mutableStateOf<Set<Int>>(emptySet()) }
    var activeTab by remember { mutableStateOf(ForgeBookSheetTab.CHAPTERS) }
    var filterQuery by remember { mutableStateOf("") }
    var previewChapterIndex by remember { mutableStateOf<Int?>(null) }
    var previewSegmentIndex by remember { mutableIntStateOf(0) }
    var activeJob by remember { mutableStateOf<Job?>(null) }

    fun releaseCachedBook(token: String?) {
        if (token == null) return
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { cache.delete(token) }
        }
    }

    fun closeSheet() {
        activeJob?.cancel()
        activeJob = null
        releaseCachedBook(book?.token)
        book = null
        parsingFileName = null
        redecoding = false
        building = false
        errorMessage = null
        titleInput = ""
        selectedIndices = emptySet()
        filterQuery = ""
        previewChapterIndex = null
        previewSegmentIndex = 0
        activeTab = ForgeBookSheetTab.CHAPTERS
        sheetOpen = false
    }

    fun startImport(uri: Uri) {
        val fileName = resolveDocumentDisplayName(context, uri)
        activeJob?.cancel()
        releaseCachedBook(book?.token)
        book = null
        errorMessage = null
        parsingFileName = fileName
        redecoding = false
        building = false
        selectedIndices = emptySet()
        filterQuery = ""
        previewChapterIndex = null
        previewSegmentIndex = 0
        activeTab = ForgeBookSheetTab.CHAPTERS
        sheetOpen = true

        activeJob = scope.launch {
            try {
                val parsed = withContext(Dispatchers.IO) {
                    val input = context.contentResolver.openInputStream(uri)
                        ?: throw BookReadException(BookReadFailure.DAMAGED)
                    input.use { stream ->
                        cache.import(fileName = fileName, input = stream)
                    }
                }
                book = parsed
                titleInput = parsed.title.ifBlank { parsed.fileName }
                selectedIndices = defaultForgeSelection(parsed.sections)
                parsingFileName = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: BookReadException) {
                parsingFileName = null
                errorMessage = formatForgeBookReadError(context, err)
            } catch (_: Exception) {
                parsingFileName = null
                errorMessage = context.getString(R.string.forge_book_error_read_failed)
            }
        }
    }

    // Registered at host level (never inside ModalBottomSheet) so picking another file survives sheet lifecycle.
    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) startImport(uri)
    }

    DisposableEffect(Unit) {
        onDispose {
            activeJob?.cancel()
            releaseCachedBook(book?.token)
        }
    }

    if (sheetOpen) {
        ForgeBookPickerSheet(
            cache = cache,
            book = book,
            parsingFileName = parsingFileName,
            redecoding = redecoding,
            building = building,
            errorMessage = errorMessage,
            titleInput = titleInput,
            onTitleChange = { titleInput = it },
            selectedIndices = selectedIndices,
            onSelectedChange = { next ->
                selectedIndices = next
                errorMessage = null
                if (previewChapterIndex == null) previewSegmentIndex = 0
            },
            activeTab = activeTab,
            onTabChange = { tab ->
                activeTab = tab
                if (tab == ForgeBookSheetTab.CHAPTERS) {
                    previewChapterIndex = null
                }
            },
            filterQuery = filterQuery,
            onFilterQueryChange = { filterQuery = it },
            previewChapterIndex = previewChapterIndex,
            onPreviewChapter = { index ->
                previewChapterIndex = index
                previewSegmentIndex = 0
                activeTab = ForgeBookSheetTab.PREVIEW
            },
            onBackToSelectionPreview = {
                previewChapterIndex = null
                previewSegmentIndex = 0
            },
            previewSegmentIndex = previewSegmentIndex,
            onPreviewSegmentChange = { previewSegmentIndex = it },
            onRepickFile = { filePicker.launch(arrayOf("*/*")) },
            onSelectCharset = { charset ->
                val current = book ?: return@ForgeBookPickerSheet
                if (redecoding || building || current.charset == charset) return@ForgeBookPickerSheet
                activeJob?.cancel()
                redecoding = true
                errorMessage = null
                activeJob = scope.launch {
                    try {
                        val updated = cache.redecode(current.token, charset)
                        if (updated == null) {
                            errorMessage = context.getString(R.string.forge_book_error_expired)
                        } else {
                            book = updated
                            selectedIndices = defaultForgeSelection(updated.sections)
                            previewChapterIndex = null
                            previewSegmentIndex = 0
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (err: BookReadException) {
                        errorMessage = formatForgeBookReadError(context, err)
                    } catch (_: Exception) {
                        errorMessage = context.getString(R.string.forge_book_error_read_failed)
                    } finally {
                        redecoding = false
                    }
                }
            },
            onConfirm = {
                val current = book ?: return@ForgeBookPickerSheet
                if (building || redecoding) return@ForgeBookPickerSheet
                val ranges = ForgeBookCache.selectedRanges(current.sections, selectedIndices)
                if (ranges.isEmpty()) {
                    errorMessage = context.getString(R.string.forge_book_none_selected)
                    return@ForgeBookPickerSheet
                }
                activeJob?.cancel()
                building = true
                errorMessage = null
                activeJob = scope.launch {
                    try {
                        val source = cache.buildSource(
                            token = current.token,
                            selectedIndices = selectedIndices,
                            nameOverride = titleInput,
                        )
                        if (source == null) {
                            building = false
                            errorMessage = context.getString(R.string.forge_book_error_expired)
                            return@launch
                        }
                        latestOnPicked(source)
                        closeSheet()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (err: BookReadException) {
                        building = false
                        errorMessage = formatForgeBookReadError(context, err)
                    } catch (_: IllegalArgumentException) {
                        building = false
                        errorMessage = context.getString(R.string.forge_book_none_selected)
                    } catch (_: Exception) {
                        building = false
                        errorMessage = context.getString(R.string.forge_book_error_read_failed)
                    }
                }
            },
            onDismiss = ::closeSheet,
        )
    }

    return { filePicker.launch(arrayOf("*/*")) }
}

@Composable
internal fun ForgeBookPicker(onPicked: (ForgeSource) -> Unit) {
    val launch = rememberForgeBookPickerLauncher(onPicked)
    OutlinedButton(
        onClick = launch,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
        modifier = Modifier.testTag("forge_book_import_button"),
    ) {
        Icon(HugeIcons.BookOpen01, contentDescription = null, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(4.dp))
        Text(
            text = stringResource(R.string.forge_book_import_button),
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ForgeBookPickerSheet(
    cache: ForgeBookCache,
    book: ForgeBook?,
    parsingFileName: String?,
    redecoding: Boolean,
    building: Boolean,
    errorMessage: String?,
    titleInput: String,
    onTitleChange: (String) -> Unit,
    selectedIndices: Set<Int>,
    onSelectedChange: (Set<Int>) -> Unit,
    activeTab: ForgeBookSheetTab,
    onTabChange: (ForgeBookSheetTab) -> Unit,
    filterQuery: String,
    onFilterQueryChange: (String) -> Unit,
    previewChapterIndex: Int?,
    onPreviewChapter: (Int) -> Unit,
    onBackToSelectionPreview: () -> Unit,
    previewSegmentIndex: Int,
    onPreviewSegmentChange: (Int) -> Unit,
    onRepickFile: () -> Unit,
    onSelectCharset: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val corner = LocalDesign.current.corner
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val busy = parsingFileName != null || redecoding || building

    val subtreeEnds = remember(book?.token, book?.sections) {
        book?.let { computeForgeSubtreeEnds(it.sections) } ?: IntArray(0)
    }
    val chapterIdxList = remember(book?.token, book?.sections) {
        book?.let { forgeChapterIndices(it.sections) } ?: emptyList()
    }
    val toggleStates = remember(book?.token, book?.sections, selectedIndices) {
        book?.let { computeForgeToggleStates(it.sections, subtreeEnds, selectedIndices) } ?: emptyList()
    }
    val selectedRanges = remember(book?.token, book?.sections, selectedIndices) {
        book?.let { ForgeBookCache.selectedRanges(it.sections, selectedIndices) } ?: emptyList()
    }
    val selectedChars = remember(selectedRanges) {
        ForgeBookCache.virtualLength(selectedRanges)
    }
    val selectedChapterCount = remember(chapterIdxList, selectedIndices) {
        chapterIdxList.count { it in selectedIndices }
    }
    val hasSelection = selectedRanges.isNotEmpty()

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.92f)
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(horizontal = 16.dp)
                    .testTag("forge_book_picker_sheet"),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = stringResource(R.string.forge_book_sheet_title),
                        style = MaterialTheme.typography.titleMedium.copy(fontSize = 16.sp, lineHeight = 22.sp),
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = onRepickFile,
                        enabled = !building,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Icon(HugeIcons.FileImport, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.forge_book_repick),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(
                            HugeIcons.Cancel01,
                            contentDescription = stringResource(R.string.forge_book_close),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }

                // Error banner (shown clearly both for failed parse and missing selection / expired cache)
                if (!errorMessage.isNullOrBlank()) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = RoundedCornerShape(corner),
                        modifier = Modifier.fillMaxWidth().testTag("forge_book_error_banner"),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Icon(
                                HugeIcons.Alert02,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = errorMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                    }
                }

                // Parsing state
                if (parsingFileName != null) {
                    Box(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 2.5.dp)
                            Text(
                                text = stringResource(R.string.forge_book_reading, parsingFileName),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = stringResource(R.string.forge_book_supported_formats),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                } else if (book == null) {
                    // Failed parse empty state with repick CTA
                    Box(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.forge_book_supported_formats),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Button(onClick = onRepickFile) {
                                Icon(HugeIcons.FileImport, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.forge_book_repick))
                            }
                        }
                    }
                } else {
                    // Book metadata + editable title
                    OutlinedTextField(
                        value = titleInput,
                        onValueChange = onTitleChange,
                        label = { Text(stringResource(R.string.forge_book_title_label)) },
                        singleLine = true,
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth().testTag("forge_book_title_input"),
                    )

                    // Format / temp notice / encoding switcher
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "${book.format.uppercase()} · ${formatBookChars(context, book.charLength)} · ${stringResource(R.string.forge_book_temp_notice)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (book.charsetChoices.isNotEmpty()) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = stringResource(R.string.forge_book_charset_label),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.align(Alignment.CenterVertically),
                                )
                                book.charsetChoices.forEach { charset ->
                                    CliChoiceChip(
                                        label = charset,
                                        selected = book.charset.equals(charset, ignoreCase = true),
                                        onClick = { onSelectCharset(charset) },
                                    )
                                }
                                if (redecoding) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(14.dp).align(Alignment.CenterVertically),
                                        strokeWidth = 2.dp,
                                    )
                                }
                            }
                        }
                        if (book.scanPages > 0 || book.issues.isNotEmpty()) {
                            ForgeBookNoticesCard(book = book)
                        }
                    }

                    // Tabs: Chapters vs Preview Range
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        SegmentedButton(
                            selected = activeTab == ForgeBookSheetTab.CHAPTERS,
                            onClick = { onTabChange(ForgeBookSheetTab.CHAPTERS) },
                            shape = segmentShape(0, 2),
                        ) {
                            Text(
                                text = stringResource(R.string.forge_book_tab_chapters, chapterIdxList.size),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        SegmentedButton(
                            selected = activeTab == ForgeBookSheetTab.PREVIEW,
                            onClick = { onTabChange(ForgeBookSheetTab.PREVIEW) },
                            shape = segmentShape(1, 2),
                        ) {
                            Text(
                                text = stringResource(R.string.forge_book_tab_preview),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    // Body
                    Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                        when (activeTab) {
                            ForgeBookSheetTab.CHAPTERS -> ForgeBookChaptersPane(
                                book = book,
                                subtreeEnds = subtreeEnds,
                                toggleStates = toggleStates,
                                selectedIndices = selectedIndices,
                                filterQuery = filterQuery,
                                enabled = !busy,
                                onFilterQueryChange = onFilterQueryChange,
                                onSelectedChange = onSelectedChange,
                                onPreviewChapter = onPreviewChapter,
                            )
                            ForgeBookSheetTab.PREVIEW -> ForgeBookPreviewPane(
                                cache = cache,
                                book = book,
                                selectedRanges = selectedRanges,
                                previewChapterIndex = previewChapterIndex,
                                segmentIndex = previewSegmentIndex,
                                onSegmentIndexChange = onPreviewSegmentChange,
                                onBackToSelection = onBackToSelectionPreview,
                            )
                        }
                    }

                    HorizontalDivider()

                    // Selection summary + explicit empty warning + footer actions
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = if (hasSelection) {
                                stringResource(
                                    R.string.forge_book_selected_summary,
                                    selectedChapterCount,
                                    chapterIdxList.size,
                                    formatBookChars(context, selectedChars),
                                )
                            } else {
                                stringResource(R.string.forge_book_none_selected)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (hasSelection) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                MaterialTheme.colorScheme.error
                            },
                            modifier = Modifier.testTag("forge_book_selection_status"),
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TextButton(onClick = onDismiss, enabled = !building) {
                                Text(stringResource(R.string.forge_book_cancel))
                            }
                            Button(
                                onClick = onConfirm,
                                enabled = hasSelection && !busy,
                                modifier = Modifier.testTag("forge_book_confirm_button"),
                            ) {
                                if (building) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(stringResource(R.string.forge_book_preparing))
                                } else {
                                    Text(stringResource(R.string.forge_book_confirm))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ForgeBookNoticesCard(book: ForgeBook) {
    val context = LocalContext.current
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f),
        shape = RoundedCornerShape(LocalDesign.current.corner),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (book.scanPages > 0) {
                Text(
                    text = stringResource(R.string.forge_book_scan_pages_notice, book.scanPages),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
            if (book.issues.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.forge_book_issues_notice, book.issues.size),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
                book.issues.take(3).forEach { issue ->
                    Text(
                        text = "• ${formatForgeIssue(context, book, issue)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ForgeBookChaptersPane(
    book: ForgeBook,
    subtreeEnds: IntArray,
    toggleStates: List<ToggleableState>,
    selectedIndices: Set<Int>,
    filterQuery: String,
    enabled: Boolean,
    onFilterQueryChange: (String) -> Unit,
    onSelectedChange: (Set<Int>) -> Unit,
    onPreviewChapter: (Int) -> Unit,
) {
    val context = LocalContext.current
    val filteredIndices = remember(book.token, book.sections, filterQuery) {
        val needle = filterQuery.trim()
        if (needle.isEmpty()) {
            book.sections.indices.toList()
        } else {
            book.sections.indices.filter { index ->
                val sec = book.sections[index]
                sec.title.contains(needle, ignoreCase = true) ||
                    sec.preview.contains(needle, ignoreCase = true)
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            CliChoiceChip(
                label = stringResource(R.string.forge_book_select_body),
                selected = false,
                onClick = { if (enabled) onSelectedChange(defaultForgeSelection(book.sections)) },
            )
            CliChoiceChip(
                label = stringResource(R.string.forge_book_select_all),
                selected = false,
                onClick = { if (enabled) onSelectedChange(book.sections.indices.toSet()) },
            )
            CliChoiceChip(
                label = stringResource(R.string.forge_book_select_none),
                selected = false,
                onClick = { if (enabled) onSelectedChange(emptySet()) },
            )
        }

        if (book.sections.size > 10) {
            OutlinedTextField(
                value = filterQuery,
                onValueChange = onFilterQueryChange,
                placeholder = { Text(stringResource(R.string.forge_book_filter_placeholder)) },
                leadingIcon = {
                    Icon(HugeIcons.Search01, contentDescription = null, modifier = Modifier.size(16.dp))
                },
                singleLine = true,
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        if (filteredIndices.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(R.string.forge_book_filter_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentPadding = PaddingValues(bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                items(items = filteredIndices, key = { it }) { index ->
                    val section = book.sections[index]
                    val state = toggleStates.getOrElse(index) { ToggleableState.Off }
                    val displayName = forgeSectionName(context, book.sections, index)
                    val indent = ((section.level - 1).coerceIn(0, 3) * 14).dp
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = enabled) {
                                onSelectedChange(
                                    toggleForgeSelection(book.sections, subtreeEnds, selectedIndices, index),
                                )
                            }
                            .padding(start = indent, top = 6.dp, bottom = 6.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        BookTriStateCheckbox(
                            state = state,
                            enabled = enabled,
                            contentDescriptionLabel = displayName,
                            onClick = {
                                onSelectedChange(
                                    toggleForgeSelection(book.sections, subtreeEnds, selectedIndices, index),
                                )
                            },
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = displayName,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = if (section.level == 1 && subtreeEnds[index] > index) {
                                        FontWeight.Medium
                                    } else {
                                        FontWeight.Normal
                                    },
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                if (section.supplement) {
                                    Surface(
                                        color = MaterialTheme.colorScheme.surfaceVariant,
                                        shape = RoundedCornerShape(4.dp),
                                    ) {
                                        Text(
                                            text = stringResource(R.string.forge_book_supplement_badge),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                        )
                                    }
                                }
                            }
                            val metaLine = buildString {
                                append(formatBookChars(context, section.chars))
                                section.startPage?.let { page ->
                                    append(" · ")
                                    append(context.getString(R.string.forge_book_page_badge, page))
                                }
                                if (section.title.isNotBlank() && section.preview.isNotBlank()) {
                                    append(" · ")
                                    append(section.preview)
                                }
                            }
                            Text(
                                text = metaLine,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (section.end > section.start) {
                            IconButton(
                                onClick = { onPreviewChapter(index) },
                                enabled = enabled,
                            ) {
                                Icon(
                                    HugeIcons.Eye,
                                    contentDescription = stringResource(R.string.forge_book_preview_chapter_cd),
                                    modifier = Modifier.size(16.dp),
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
private fun ForgeBookPreviewPane(
    cache: ForgeBookCache,
    book: ForgeBook,
    selectedRanges: List<DistillTextRange>,
    previewChapterIndex: Int?,
    segmentIndex: Int,
    onSegmentIndexChange: (Int) -> Unit,
    onBackToSelection: () -> Unit,
) {
    val context = LocalContext.current
    val chapter = previewChapterIndex?.let { book.sections.getOrNull(it) }
    val activeRanges = remember(chapter, selectedRanges) {
        if (chapter != null && chapter.end > chapter.start) {
            listOf(DistillTextRange(chapter.start, chapter.end))
        } else {
            selectedRanges
        }
    }
    val totalChars = remember(activeRanges) { ForgeBookCache.virtualLength(activeRanges) }
    val segmentCount = remember(totalChars) {
        if (totalChars <= 0) 0 else ((totalChars - 1) / FORGE_BOOK_PREVIEW_SEGMENT_CHARS) + 1
    }
    val safeSegment = segmentIndex.coerceIn(0, (segmentCount - 1).coerceAtLeast(0))

    var previewText by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var previewError by remember { mutableStateOf<String?>(null) }
    val scrollState = rememberScrollState()

    LaunchedEffect(book.token, book.charset, activeRanges, safeSegment) {
        if (activeRanges.isEmpty() || totalChars <= 0) {
            previewText = ""
            previewError = null
            loading = false
            return@LaunchedEffect
        }
        loading = true
        previewError = null
        try {
            val loaded = cache.readRangesSegment(
                token = book.token,
                ranges = activeRanges,
                segmentStart = safeSegment * FORGE_BOOK_PREVIEW_SEGMENT_CHARS,
                segmentLength = FORGE_BOOK_PREVIEW_SEGMENT_CHARS,
            )
            if (loaded == null) {
                previewText = ""
                previewError = context.getString(R.string.forge_book_error_expired)
            } else {
                previewText = loaded
                scrollState.scrollTo(0)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            previewText = ""
            previewError = context.getString(R.string.forge_book_error_read_failed)
        } finally {
            loading = false
        }
    }

    if (activeRanges.isEmpty()) {
        Box(
            modifier = Modifier.fillMaxWidth().padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = stringResource(R.string.forge_book_preview_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (chapter != null && previewChapterIndex != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(
                        R.string.forge_book_preview_chapter_header,
                        forgeSectionName(context, book.sections, previewChapterIndex),
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onBackToSelection) {
                    Text(stringResource(R.string.forge_book_preview_back_to_selection))
                }
            }
        } else {
            Text(
                text = stringResource(
                    R.string.forge_book_preview_range_info,
                    activeRanges.size,
                    formatBookChars(context, totalChars),
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (segmentCount > 1) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                OutlinedButton(
                    onClick = { onSegmentIndexChange((safeSegment - 1).coerceAtLeast(0)) },
                    enabled = safeSegment > 0 && !loading,
                ) {
                    Icon(HugeIcons.ArrowLeft01, contentDescription = null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.forge_book_preview_prev))
                }
                Text(
                    text = stringResource(R.string.forge_book_preview_segment, safeSegment + 1, segmentCount),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    onClick = { onSegmentIndexChange((safeSegment + 1).coerceAtMost(segmentCount - 1)) },
                    enabled = safeSegment < segmentCount - 1 && !loading,
                ) {
                    Text(stringResource(R.string.forge_book_preview_next))
                    Spacer(Modifier.width(4.dp))
                    Icon(HugeIcons.ArrowRight01, contentDescription = null, modifier = Modifier.size(14.dp))
                }
            }
        }

        Surface(
            shape = RoundedCornerShape(LocalDesign.current.corner),
            border = BorderStroke(0.65.dp, MaterialTheme.colorScheme.outlineVariant),
            color = MaterialTheme.colorScheme.surfaceContainerLowest,
            modifier = Modifier.fillMaxWidth().weight(1f),
        ) {
            when {
                loading -> Box(
                    modifier = Modifier.fillMaxWidth().padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                }
                previewError != null -> Box(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = previewError.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                else -> SelectionContainer {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(scrollState)
                            .padding(12.dp),
                    ) {
                        Text(
                            text = previewText,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                }
            }
        }
    }
}

private fun defaultForgeSelection(sections: List<ForgeBookSection>): Set<Int> {
    val body = sections.indices.filterTo(HashSet()) { sections[it].selected }
    return body.ifEmpty { sections.indices.toSet() }
}

private fun forgeChapterIndices(sections: List<ForgeBookSection>): List<Int> =
    sections.indices.filterNot { index ->
        val section = sections[index]
        section.start == section.end && (sections.getOrNull(index + 1)?.level ?: 0) > section.level
    }

private fun computeForgeSubtreeEnds(sections: List<ForgeBookSection>): IntArray {
    val n = sections.size
    val ends = IntArray(n)
    val stack = ArrayList<Int>()
    for (i in n - 1 downTo 0) {
        val level = sections[i].level
        while (stack.isNotEmpty() && sections[stack.last()].level > level) {
            stack.removeAt(stack.lastIndex)
        }
        ends[i] = (stack.lastOrNull() ?: n) - 1
        stack.add(i)
    }
    return ends
}

private fun computeForgeToggleStates(
    sections: List<ForgeBookSection>,
    subtreeEnds: IntArray,
    selected: Set<Int>,
): List<ToggleableState> {
    val n = sections.size
    val prefix = IntArray(n + 1)
    for (i in 0 until n) {
        prefix[i + 1] = prefix[i] + if (i in selected) 1 else 0
    }
    return List(n) { i ->
        val end = subtreeEnds[i]
        if (end <= i) {
            if (i in selected) ToggleableState.On else ToggleableState.Off
        } else {
            val rangeStart = if (sections[i].end > sections[i].start) i else i + 1
            val total = end - rangeStart + 1
            val chosen = prefix[end + 1] - prefix[rangeStart]
            when {
                chosen <= 0 -> ToggleableState.Off
                chosen >= total -> ToggleableState.On
                else -> ToggleableState.Indeterminate
            }
        }
    }
}

private fun toggleForgeSelection(
    sections: List<ForgeBookSection>,
    subtreeEnds: IntArray,
    currentSelected: Set<Int>,
    index: Int,
): Set<Int> {
    val end = subtreeEnds[index]
    val next = HashSet(currentSelected)
    if (end <= index) {
        if (index in next) next.remove(index) else next.add(index)
        return next
    }
    val rangeStart = if (sections[index].end > sections[index].start) index else index + 1
    val allSelected = (rangeStart..end).all { it in currentSelected }
    if (allSelected) {
        for (i in index..end) next.remove(i)
    } else {
        for (i in index..end) next.add(i)
    }
    return next
}

private fun forgeSectionName(
    context: Context,
    sections: List<ForgeBookSection>,
    index: Int,
): String {
    val section = sections.getOrNull(index)
        ?: return context.getString(R.string.forge_book_section_fallback, index + 1)
    return section.title.ifBlank {
        section.preview.ifBlank { context.getString(R.string.forge_book_section_fallback, index + 1) }
    }
}

private fun findForgeSectionForOffset(sections: List<ForgeBookSection>, offset: Int): Int {
    if (sections.isEmpty()) return 0
    val exact = sections.indexOfFirst { it.start == offset && it.end == offset }
    if (exact >= 0) return exact
    val containing = sections.indexOfFirst { offset >= it.start && offset < it.end }
    if (containing >= 0) return containing
    val before = sections.indexOfLast { it.start <= offset }
    return if (before >= 0) before else 0
}

private fun formatForgeIssue(
    context: Context,
    book: ForgeBook,
    issue: ForgeBookIssue,
): String {
    val sectionName = forgeSectionName(
        context = context,
        sections = book.sections,
        index = findForgeSectionForOffset(book.sections, issue.offset),
    )
    return when (issue.kind) {
        "missing_file" -> context.getString(R.string.forge_book_issue_missing, issue.detail)
        "unreadable" -> context.getString(R.string.forge_book_issue_unreadable, issue.detail)
        "empty_section" -> context.getString(R.string.forge_book_issue_empty, issue.detail.ifBlank { sectionName })
        "garbled" -> context.getString(R.string.forge_book_issue_garbled, issue.detail.ifBlank { sectionName }, issue.count)
        else -> issue.detail.ifBlank { sectionName }
    }
}

private fun formatForgeBookReadError(context: Context, error: BookReadException): String {
    if (error.failure == BookReadFailure.EMPTY && error.detail == ForgeBookCache.DETAIL_PDF_SCAN_ONLY) {
        return context.getString(R.string.forge_book_error_pdf_scan_only)
    }
    return context.getString(bookReadErrorRes(error.failure))
}
