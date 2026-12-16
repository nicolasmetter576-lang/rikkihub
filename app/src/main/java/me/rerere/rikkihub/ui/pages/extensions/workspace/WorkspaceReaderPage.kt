package me.rerere.rikkihub.ui.pages.extensions.workspace

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.times
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.TextFont
import me.rerere.rikkihub.R
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.pages.extensions.workspace.book.rememberWorkspaceBook
import me.rerere.rikkihub.ui.theme.LocalAmoledStrong
import me.rerere.rikkihub.ui.theme.amoledOutlineBorder
import me.rerere.workspace.WorkspaceStorageArea
import org.koin.compose.koinInject
import me.rerere.rikkihub.ui.theme.LocalReadingColors
import me.rerere.rikkihub.ui.theme.ReadingScene
import me.rerere.rikkihub.ui.theme.ReadingSurface
import androidx.compose.ui.unit.IntSize

private val ReadingColumnWidth = 780.dp

/** The chapter file being read and whether to open it at its end (paging backwards from the next chapter). */
private data class ReaderChapter(val path: String, val fromEnd: Boolean = false)

/** Styled reading text together with per-line character slices in [text]. */
internal class ReaderDocument(
    val text: AnnotatedString,
    val lineRanges: List<IntRange>,
    val lineStarts: IntArray = IntArray(lineRanges.size) { lineRanges[it].first },
    val lineEnds: IntArray = IntArray(lineRanges.size) { lineRanges[it].last + 1 },
) {
    fun line(index: Int, quote: Color? = null): AnnotatedString = slice(lineStarts[index], lineEnds[index], quote)

    // Only repaint the visible page or line. The measured chapter stays immutable.
    fun slice(start: Int, end: Int, quote: Color?): AnnotatedString {
        val part = text.subSequence(start, end)
        if (quote == null || part.spanStyles.none { it.tag == "quote" && it.item.color != quote }) return part
        return AnnotatedString(part.text, spanStyles = part.spanStyles.map {
            if (it.tag == "quote") it.copy(item = it.item.copy(color = quote)) else it
        })
    }
}

private class ChapterLinesCache {
    var lines: List<ReaderLine>? = null
}

private class ReaderChapterPageCache {
    var text: AnnotatedString? = null
    var style: TextStyle? = null
    var width: Int = -1
    var height: Int = -1
    var ranges: List<IntRange>? = null

    fun get(text: AnnotatedString, style: TextStyle, width: Int, height: Int): List<IntRange>? {
        if (this.text == text && this.style == style && this.width == width && this.height == height) {
            return ranges
        }
        return null
    }

    fun put(text: AnnotatedString, style: TextStyle, width: Int, height: Int, ranges: List<IntRange>) {
        this.text = text
        this.style = style
        this.width = width
        this.height = height
        this.ranges = ranges
    }
}

/** Minimal viewport geometry of one visible LazyColumn item for pure scroll-progress calculation. */
internal data class VisibleReaderItem(
    val index: Int,
    val offsetPx: Int,
    val sizePx: Int,
)

/**
 * Reading mode for a Markdown / plain text file: persistent top bar (never occluding body text),
 * switchable between horizontal pages and vertical scrolling. Left/right thirds turn or scroll one
 * screen; the middle third toggles the translucent bottom progress bar (with fast-scrub slider and
 * multi-chapter buttons annotated with chapter filenames).
 */
@Composable
fun WorkspaceReaderPage(
    id: String,
    area: WorkspaceStorageArea,
    path: String,
    expectedSource: String? = null,
    header: (@Composable (String, @Composable () -> Unit) -> Unit)? = null,
) {
    val repository = koinInject<WorkspaceRepository>()
    val nav = LocalNavController.current
    val folder = path.substringBeforeLast('/', missingDelimiterValue = "")
    var chapter by rememberSaveable(stateSaver = androidx.compose.runtime.saveable.Saver<ReaderChapter, String>(
        save = { it.path },
        restore = { ReaderChapter(it) },
    )) { mutableStateOf(ReaderChapter(path)) }
    var progressVisible by rememberSaveable { mutableStateOf(false) }
    var typographyOpen by remember { mutableStateOf(false) }
    // A book reads in its own order, across folders; any other folder reads by file name.
    val book = rememberWorkspaceBook(id, area)
    val bookChapters = book?.entries?.filterNot { it.missing }?.map { it.path }?.takeIf { path in it }
    val folderChapters by produceState<List<String>>(listOf(path), id, area, folder) {
        value = runCatching { repository.listFiles(id, area, folder) }.getOrNull()
            ?.filter { !it.isDirectory && isReadableName(it.name) }
            ?.sortedWith(compareBy(naturalNameOrder) { it.name })
            ?.map { it.path }
            ?.takeIf { path in it }
            ?: listOf(path)
    }
    val chapters = bookChapters ?: folderChapters
    fun titleOf(chapterPath: String): String =
        book?.takeIf { bookChapters != null }?.entryByPath(chapterPath)?.title ?: chapterPath.substringAfterLast('/')
    val position = chapters.indexOf(chapter.path)
    val previous = chapters.getOrNull(position - 1)
    val next = chapters.getOrNull(position + 1)
    val previousTitle = previous?.let(::titleOf)
    val nextTitle = next?.let(::titleOf)
    val verticalScroll = LocalSettings.current.displaySetting.workspaceReaderVerticalScroll

    // Explicit onSurface: outside a Surface the content color is black, unreadable on dark themes.
    val style = rememberWorkspaceEditorTextStyle(MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface))
    val measurer = rememberTextMeasurer(cacheSize = 0)
    val quotedColor = workspaceQuotedTextColor()
    val layoutStyle = remember(style) { style.copy(color = Color.Unspecified) }

    val tablet = me.rerere.rikkihub.ui.context.LocalTablet.current
    BackHandler(enabled = progressVisible && (header == null || tablet?.rightBack == true)) { progressVisible = false }
    if (header != null) {
        header(titleOf(chapter.path)) {
            IconButton(onClick = { typographyOpen = true }, modifier = Modifier.testTag("workspace_reader_typography")) {
                Icon(HugeIcons.TextFont, contentDescription = stringResource(R.string.editor_typography_title))
            }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .systemBarsPadding(),
    ) {
        if (header == null) ReaderTopBar(
            fileName = titleOf(chapter.path),
            chapterIndex = position,
            chapterCount = chapters.size,
            onBack = { nav.popBackStack() },
            onOpenTypography = { typographyOpen = true },
        )

        // Each chapter loads from scratch: no frame shows the new chapter with the previous one's text.
        key(chapter.path) {
            var anchorCharOffset by rememberSaveable(chapter) {
                mutableIntStateOf(if (chapter.fromEnd) Int.MAX_VALUE else 0)
            }
            val linesCache = remember { ChapterLinesCache() }
            val pageCache = remember { ReaderChapterPageCache() }
            val markdown = isWorkspaceMarkdownFile(chapter.path)
            val docResult by produceState<Result<ReaderDocument>?>(
                null, id, area, chapter.path, markdown, style.fontSize, quotedColor.isSpecified,
            ) {
                try {
                    val parsedLines = linesCache.lines ?: run {
                        val rawContent = if (expectedSource != null) {
                            repository.EditorFile(id, area, chapter.path).read(expectedSource.takeIf { chapter.path == path }).first.content
                        } else repository.readTextSnapshotForPreview(id, area, chapter.path).content
                        withContext(Dispatchers.Default) {
                            currentCoroutineContext().ensureActive()
                            readingLines(rawContent, markdown)
                        }.also { linesCache.lines = it }
                    }
                    val built = withContext(Dispatchers.Default) {
                        val ctx = currentCoroutineContext()
                        buildReaderDocument(parsedLines, style, quotedColor) { ctx.ensureActive() }
                    }
                    value = Result.success(built)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    value = Result.failure(error)
                }
            }
            val loaded = docResult
            var readingViewport by remember { mutableStateOf(IntSize.Zero) }
            if (typographyOpen) {
                WorkspaceEditorTypographySheet(
                    scene = ReadingScene.READ,
                    viewport = if (header != null && tablet?.rightVisible == false) IntSize.Zero else readingViewport,
                    sample = loaded?.getOrNull()?.text?.text?.let { text ->
                        val start = anchorCharOffset.coerceIn(0, (text.length - 600).coerceAtLeast(0))
                        text.substring(start, (start + 600).coerceAtMost(text.length))
                    }.orEmpty(),
                    onDismiss = { typographyOpen = false },
                    topRows = {
                        Text(stringResource(R.string.setting_workspace_reader), style = MaterialTheme.typography.titleMedium)
                        WorkspaceReaderModeRow()
                        HorizontalDivider()
                        WorkspaceReaderVolumeKeysRow()
                    },
                )
            }
            ReadingSurface(
                ReadingScene.READ, Modifier.weight(1f).fillMaxWidth(),
                provideTheme = false, onViewport = { readingViewport = it },
            ) {
                when {
                    loaded == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                    loaded.isFailure -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(stringResource(R.string.workspace_editor_unavailable), color = MaterialTheme.colorScheme.error)
                    }
                    else -> {
                        val document = loaded.getOrThrow()
                        val ink = LocalReadingColors.current?.ink ?: style.color
                        val quote = workspaceQuotedTextColor()
                        if (verticalScroll) {
                            ReaderScrollContent(
                                chapter = chapter,
                                document = document,
                                style = layoutStyle,
                                ink = ink,
                                quote = quote,
                                initialCharOffset = anchorCharOffset,
                                onAnchorChange = { anchorCharOffset = it },
                                fileName = titleOf(chapter.path),
                                chapterIndex = position,
                                chapterCount = chapters.size,
                                previousTitle = previousTitle,
                                nextTitle = nextTitle,
                                progressVisible = progressVisible,
                                onToggleProgress = { progressVisible = !progressVisible },
                                onSwipePrevious = { previous?.let { chapter = ReaderChapter(it, fromEnd = true) } },
                                onJumpPrevious = { previous?.let { chapter = ReaderChapter(it) } },
                                onJumpNext = { next?.let { chapter = ReaderChapter(it) } },
                            )
                        } else {
                            ReaderPagedContent(
                                chapter = chapter,
                                document = document,
                                pageCache = pageCache,
                                style = layoutStyle,
                                ink = ink,
                                quote = quote,
                                measurer = measurer,
                                initialCharOffset = anchorCharOffset,
                                onAnchorChange = { anchorCharOffset = it },
                                fileName = titleOf(chapter.path),
                                chapterIndex = position,
                                chapterCount = chapters.size,
                                previousTitle = previousTitle,
                                nextTitle = nextTitle,
                                progressVisible = progressVisible,
                                onToggleProgress = { progressVisible = !progressVisible },
                                onSwipePrevious = { previous?.let { chapter = ReaderChapter(it, fromEnd = true) } },
                                onJumpPrevious = { previous?.let { chapter = ReaderChapter(it) } },
                                onJumpNext = { next?.let { chapter = ReaderChapter(it) } },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReaderTopBar(
    fileName: String,
    chapterIndex: Int,
    chapterCount: Int,
    onBack: () -> Unit,
    onOpenTypography: () -> Unit,
) {
    val amoled = LocalAmoledStrong.current
    Surface(
        color = if (amoled) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.surfaceContainer,
        contentColor = MaterialTheme.colorScheme.onSurface,
        tonalElevation = if (amoled) 0.dp else 2.dp,
        modifier = Modifier.fillMaxWidth().testTag("workspace_reader_top_bar"),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(vertical = 2.dp),
            ) {
                IconButton(onClick = onBack, modifier = Modifier.testTag("workspace_reader_back")) {
                    Icon(HugeIcons.ArrowLeft01, contentDescription = stringResource(R.string.back))
                }
                Column(Modifier.weight(1f).padding(end = 4.dp)) {
                    Text(
                        text = fileName,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (chapterCount > 1 && chapterIndex >= 0) {
                        Text(
                            text = stringResource(R.string.workspace_reader_chapter, chapterIndex + 1, chapterCount),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                IconButton(onClick = onOpenTypography, modifier = Modifier.testTag("workspace_reader_typography")) {
                    Icon(HugeIcons.TextFont, contentDescription = stringResource(R.string.editor_typography_title))
                }
            }
            HorizontalDivider(
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (amoled) 0.7f else 0.45f),
            )
        }
    }
}

/** Registers the volume-key page-turning listener for this reader mode while [onTurn] is active. */
@Composable
private fun ReaderVolumeKeyEffect(onTurn: (Int) -> Unit) {
    val volumeKeys by rememberUpdatedState(LocalSettings.current.displaySetting.workspaceReaderVolumeKeys)
    val latestTurn by rememberUpdatedState(onTurn)
    val activity = LocalActivity.current as? RouteActivity
    val tablet = me.rerere.rikkihub.ui.context.LocalTablet.current
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val ownsKeys = tablet?.let { it.activeChatId == null || it.rightBack } != false
    DisposableEffect(activity, ownsKeys) {
        val listener: (Boolean) -> Boolean = listener@{ isVolumeUp ->
            if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return@listener false
            if (volumeKeys) latestTurn(if (isVolumeUp) -1 else 1)
            volumeKeys
        }
        if (ownsKeys) activity?.volumeKeyListeners?.add(listener)
        onDispose { activity?.volumeKeyListeners?.remove(listener) }
    }
}

/** Splits reading-surface taps into left/right thirds (backward/forward) and middle third (progress bar toggle). */
@Composable
private fun Modifier.readerTapZones(
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onToggleProgress: () -> Unit,
): Modifier {
    val latestPrevious by rememberUpdatedState(onPrevious)
    val latestNext by rememberUpdatedState(onNext)
    val latestToggle by rememberUpdatedState(onToggleProgress)
    return pointerInput(Unit) {
        detectTapGestures { offset ->
            when {
                offset.x < size.width / 3f -> latestPrevious()
                offset.x > size.width * 2f / 3f -> latestNext()
                else -> latestToggle()
            }
        }
    }
}

@Composable
private fun ColumnScope.ReaderFooterText(text: String, style: TextStyle, hidden: Boolean) {
    Text(
        text = text,
        style = style,
        color = LocalReadingColors.current?.ink ?: MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .align(Alignment.End)
            .padding(vertical = 6.dp)
            .alpha(if (hidden) 0f else 1f)
            .testTag("workspace_reader_page"),
    )
}

/**
 * Horizontal paged reading view, plus a turning page at each end when there is a chapter on that
 * side: settling on it switches chapters (to the first page forwards, the last page backwards).
 */
@Composable
private fun ReaderPagedContent(
    chapter: ReaderChapter,
    document: ReaderDocument,
    pageCache: ReaderChapterPageCache,
    style: TextStyle,
    ink: Color,
    quote: Color,
    measurer: TextMeasurer,
    initialCharOffset: Int,
    onAnchorChange: (Int) -> Unit,
    fileName: String,
    chapterIndex: Int,
    chapterCount: Int,
    previousTitle: String?,
    nextTitle: String?,
    progressVisible: Boolean,
    onToggleProgress: () -> Unit,
    onSwipePrevious: () -> Unit,
    onJumpPrevious: () -> Unit,
    onJumpNext: () -> Unit,
) {
    val text = document.text
    val footerStyle = MaterialTheme.typography.labelSmall
    val latestAnchorOffset by rememberUpdatedState(initialCharOffset)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val horizontalPaddingPx = with(density) { 40.dp.toPx() }
        val topPaddingPx = with(density) { 6.dp.toPx() }
        val footerHeight = with(density) { (footerStyle.lineHeight.takeIf { it.isSpecified } ?: 16.sp).toPx() } + with(density) { 12.dp.toPx() }
        val width = (constraints.maxWidth - horizontalPaddingPx).toInt().coerceIn(1, with(density) { ReadingColumnWidth.roundToPx() })
        val height = (constraints.maxHeight - topPaddingPx - footerHeight).toInt().coerceAtLeast(1)
        val exactCached = pageCache.get(text, style, width, height)
        val pages by produceState<Pair<String, List<IntRange>>?>(
            initialValue = exactCached?.let { text.text to it }
                ?: pageCache.ranges?.takeIf { pageCache.text?.text == text.text }?.let { text.text to it },
            document, style, width, height,
        ) {
            pageCache.get(text, style, width, height)?.let {
                value = text.text to it
                return@produceState
            }
            val computed = withContext(Dispatchers.Default) {
                paginateDocument(measurer, document, style, width, height)
            }
            pageCache.put(text, style, width, height, computed)
            value = text.text to computed
        }
        // produceState keeps its last value until the new pagination arrives: ranges of another text
        // could reach past this one's end. A new style keeps the text, so its old ranges stay usable meanwhile.
        val ranges = exactCached ?: pages?.takeIf { it.first == text.text }?.second
        if (ranges == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            return@BoxWithConstraints
        }
        val lead = if (previousTitle != null) 1 else 0
        val count = ranges.size + lead + if (nextTitle != null) 1 else 0
        // A new pager per chapter and layout, anchored to the current reading character offset.
        key(chapter, ranges) {
            val initialContentPage = remember(chapter, ranges) {
                pageForCharOffset(ranges, latestAnchorOffset)
            }
            val pager = rememberPagerState(initialPage = lead + initialContentPage) { count }
            val scope = rememberCoroutineScope()
            fun turn(by: Int) = scope.launch { pager.animateScrollToPage((pager.currentPage + by).coerceIn(0, count - 1)) }
            ReaderVolumeKeyEffect(::turn)

            LaunchedEffect(pager.settledPage, ranges) {
                when {
                    previousTitle != null && pager.settledPage == 0 -> onSwipePrevious()
                    nextTitle != null && pager.settledPage == count - 1 -> onJumpNext()
                    else -> {
                        val contentPage = pager.settledPage - lead
                        if (contentPage in ranges.indices && contentPage != pageForCharOffset(ranges, latestAnchorOffset)) {
                            onAnchorChange(ranges[contentPage].first)
                        }
                    }
                }
            }

            Column(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
                HorizontalPager(
                    state = pager,
                    modifier = Modifier.weight(1f).fillMaxWidth().padding(top = 6.dp).testTag("workspace_reader_pager"),
                ) { index ->
                    val page = index - lead
                    Box(
                        Modifier
                            .fillMaxSize()
                            .readerTapZones(
                                onPrevious = { turn(-1) },
                                onNext = { turn(1) },
                                onToggleProgress = onToggleProgress,
                            ),
                    ) {
                        when {
                            page < 0 -> ChapterTurn(previousTitle.orEmpty())
                            page > ranges.lastIndex -> ChapterTurn(nextTitle.orEmpty())
                            else -> Text(
                                remember(document, ranges[page], quote) {
                                    document.slice(ranges[page].first, ranges[page].last + 1, quote)
                                },
                                style = style,
                                color = ink,
                                modifier = Modifier.align(Alignment.TopCenter).widthIn(max = ReadingColumnWidth).fillMaxWidth(),
                            )
                        }
                    }
                }
                val current = (pager.currentPage - lead).coerceIn(0, ranges.lastIndex)
                ReaderFooterText(text = "${current + 1} / ${ranges.size}", style = footerStyle, hidden = progressVisible)
            }

            val current = (pager.currentPage - lead).coerceIn(0, ranges.lastIndex)
            var draggingPage by remember(ranges) { mutableStateOf<Float?>(null) }
            var scrollJob by remember(ranges) { mutableStateOf<Job?>(null) }
            val shownPage = draggingPage?.let { sliderValueToPage(it, ranges.size) } ?: current
            val percent = readerPagePercent(shownPage, ranges.size)

            ReaderProgressOverlay(
                visible = progressVisible,
                fileName = fileName,
                chapterIndex = chapterIndex,
                chapterCount = chapterCount,
                progressLabel = "${shownPage + 1} / ${ranges.size} · $percent%",
                sliderValue = if (ranges.size <= 1) 0f else (draggingPage ?: current.toFloat()),
                sliderRange = 0f..(ranges.lastIndex.coerceAtLeast(1)).toFloat(),
                sliderEnabled = ranges.size > 1,
                onSliderChange = { raw ->
                    draggingPage = raw
                    val target = sliderValueToPage(raw, ranges.size)
                    val pagerTarget = lead + target
                    scrollJob?.cancel()
                    if (pager.currentPage != pagerTarget) {
                        scrollJob = scope.launch { pager.scrollToPage(pagerTarget) }
                    }
                },
                onSliderFinished = {
                    val raw = draggingPage ?: return@ReaderProgressOverlay
                    val target = sliderValueToPage(raw, ranges.size)
                    scrollJob?.cancel()
                    scrollJob = scope.launch {
                        pager.scrollToPage(lead + target)
                        onAnchorChange(ranges[target].first)
                        draggingPage = null
                    }
                },
                previousTitle = previousTitle,
                nextTitle = nextTitle,
                onPreviousChapter = onJumpPrevious,
                onNextChapter = onJumpNext,
            )
        }
    }
}

/**
 * Continuous vertical scroll reading view built over line slices in [document], supporting touch
 * scrolling, left/right-third viewport taps, middle-third progress bar toggle, and fast-scrubbing.
 */
@Composable
private fun ReaderScrollContent(
    chapter: ReaderChapter,
    document: ReaderDocument,
    style: TextStyle,
    ink: Color,
    quote: Color,
    initialCharOffset: Int,
    onAnchorChange: (Int) -> Unit,
    fileName: String,
    chapterIndex: Int,
    chapterCount: Int,
    previousTitle: String?,
    nextTitle: String?,
    progressVisible: Boolean,
    onToggleProgress: () -> Unit,
    onSwipePrevious: () -> Unit,
    onJumpPrevious: () -> Unit,
    onJumpNext: () -> Unit,
) {
    val footerStyle = MaterialTheme.typography.labelSmall
    val latestAnchorOffset by rememberUpdatedState(initialCharOffset)
    val lineRanges = document.lineRanges
    val lineStarts = document.lineStarts
    val lineEnds = document.lineEnds
    val lineWeights = remember(document) {
        IntArray(lineStarts.size) { i -> (lineEnds[i] - lineStarts[i]).coerceAtLeast(1) }
    }
    val cumStarts = remember(lineWeights) { cumulativeWeights(lineWeights) }
    val totalWeight = remember(lineWeights, cumStarts) {
        if (lineWeights.isEmpty()) 0 else cumStarts[cumStarts.lastIndex] + lineWeights[lineWeights.lastIndex]
    }
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = lineIndexForCharOffset(lineRanges, initialCharOffset),
    )
    LaunchedEffect(chapter, lineRanges) {
        if (initialCharOffset == Int.MAX_VALUE && lineRanges.isNotEmpty()) {
            listState.scrollToItem(lineRanges.lastIndex, 100_000)
        }
    }

    val currentFraction by remember(listState, lineWeights, cumStarts, totalWeight) {
        derivedStateOf {
            verticalScrollFraction(
                layoutInfo = listState.layoutInfo,
                lineWeights = lineWeights,
                cumStarts = cumStarts,
                totalWeight = totalWeight,
            )
        }
    }
    val canScroll by remember(listState) {
        derivedStateOf { listState.canScrollBackward || listState.canScrollForward }
    }
    LaunchedEffect(listState.isScrollInProgress, listState.firstVisibleItemIndex, lineRanges) {
        if (!listState.isScrollInProgress && lineRanges.isNotEmpty()) {
            val idx = listState.firstVisibleItemIndex.coerceIn(0, lineRanges.lastIndex)
            if (idx != lineIndexForCharOffset(lineRanges, latestAnchorOffset)) {
                onAnchorChange(lineRanges[idx].first)
            }
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val horizontalPaddingPx = with(density) { 40.dp.toPx() }
        val footerHeight = with(density) { (footerStyle.lineHeight.takeIf { it.isSpecified } ?: 16.sp).toPx() } + with(density) { 12.dp.toPx() }
        val contentWidthPx = (constraints.maxWidth - horizontalPaddingPx).coerceIn(1f, with(density) { ReadingColumnWidth.toPx() })
        val viewportHeightPx = (constraints.maxHeight - footerHeight).coerceAtLeast(1f)
        val fontSizePx = with(density) { (style.fontSize.takeIf { it.isSpecified } ?: 16.sp).toPx() }
        val lineHeightPx = with(density) { (style.lineHeight.takeIf { it.isSpecified } ?: 24.sp).toPx() }.coerceAtLeast(fontSizePx)
        val approxCharsPerLine = (contentWidthPx / (fontSizePx * 0.85f)).coerceAtLeast(10f)
        val scope = rememberCoroutineScope()

        fun scrollStep(by: Int, volumeTriggered: Boolean) {
            scope.launch {
                when {
                    volumeTriggered && by > 0 && !listState.canScrollForward && nextTitle != null -> onJumpNext()
                    volumeTriggered && by < 0 && !listState.canScrollBackward && previousTitle != null -> onSwipePrevious()
                    else -> listState.animateScrollBy(by * viewportHeightPx * 0.88f)
                }
            }
        }
        ReaderVolumeKeyEffect { by -> scrollStep(by, volumeTriggered = true) }

        var draggingFraction by remember(chapter.path) { mutableStateOf<Float?>(null) }
        var dragVisibleSpan by remember(chapter.path) { mutableStateOf(0f) }
        var scrollJob by remember(chapter.path) { mutableStateOf<Job?>(null) }
        val shownFraction = draggingFraction ?: currentFraction
        val totalListItems = lineRanges.size + if (chapterCount > 1) 1 else 0

        Column(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .readerTapZones(
                        onPrevious = { scrollStep(-1, volumeTriggered = false) },
                        onNext = { scrollStep(1, volumeTriggered = false) },
                        onToggleProgress = onToggleProgress,
                    ),
            ) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize().testTag("workspace_reader_scroll"),
                ) {
                    items(count = lineRanges.size, key = { it }) { index ->
                        val topPad = if (index == 0) 6.dp else 0.dp
                        val bottomPad = if (index == lineRanges.lastIndex) 12.dp else 0.dp
                        Text(
                            text = remember(document, index, quote) { document.line(index, quote) },
                            style = style,
                            color = ink,
                            modifier = Modifier.fillMaxWidth().wrapContentWidth().widthIn(max = ReadingColumnWidth)
                                .fillMaxWidth().padding(top = topPad, bottom = bottomPad),
                        )
                    }
                    if (chapterCount > 1) {
                        item(key = "chapter_footer") {
                            ReaderScrollChapterFooter(
                                previousTitle = previousTitle,
                                nextTitle = nextTitle,
                                onPrevious = onJumpPrevious,
                                onNext = onJumpNext,
                            )
                        }
                    }
                }
            }

            ReaderFooterText(text = "${readerScrollPercent(shownFraction)}%", style = footerStyle, hidden = progressVisible)
        }

        suspend fun jumpToFraction(fraction: Float, visibleSpan: Float) {
            if (lineRanges.isEmpty()) return
            when {
                fraction <= 0.001f -> listState.scrollToItem(0, 0)
                fraction >= 0.999f -> listState.scrollToItem((totalListItems - 1).coerceAtLeast(0), 100_000)
                else -> {
                    val (targetIdx, inLineFraction) = verticalScrollTarget(
                        fraction = fraction,
                        lineWeights = lineWeights,
                        cumStarts = cumStarts,
                        totalWeight = totalWeight,
                        visibleWeightSpan = visibleSpan,
                    )
                    val estLines = ceil(lineWeights[targetIdx] / approxCharsPerLine).coerceAtLeast(1f)
                    val subOffset = (inLineFraction * estLines * lineHeightPx).roundToInt().coerceAtLeast(0)
                    listState.scrollToItem(targetIdx, subOffset)
                }
            }
        }

        ReaderProgressOverlay(
            visible = progressVisible,
            fileName = fileName,
            chapterIndex = chapterIndex,
            chapterCount = chapterCount,
            progressLabel = "${readerScrollPercent(shownFraction)}%",
            sliderValue = if (canScroll) shownFraction else 1f,
            sliderRange = 0f..1f,
            sliderEnabled = canScroll,
            onSliderChange = { raw ->
                val span = if (draggingFraction == null) {
                    estimateVisibleWeight(listState.layoutInfo, lineWeights).also { dragVisibleSpan = it }
                } else dragVisibleSpan
                draggingFraction = raw
                scrollJob?.cancel()
                scrollJob = scope.launch { jumpToFraction(raw, span) }
            },
            onSliderFinished = {
                val raw = draggingFraction ?: return@ReaderProgressOverlay
                val span = dragVisibleSpan
                scrollJob?.cancel()
                scrollJob = scope.launch {
                    jumpToFraction(raw, span)
                    if (lineRanges.isNotEmpty()) {
                        val idx = listState.firstVisibleItemIndex.coerceIn(0, lineRanges.lastIndex)
                        onAnchorChange(lineRanges[idx].first)
                    }
                    draggingFraction = null
                }
            },
            previousTitle = previousTitle,
            nextTitle = nextTitle,
            onPreviousChapter = onJumpPrevious,
            onNextChapter = onJumpNext,
        )
    }
}

@Composable
private fun ReaderScrollChapterFooter(
    previousTitle: String?,
    nextTitle: String?,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ReaderChapterButton(
                label = stringResource(R.string.workspace_reader_previous_chapter),
                fileName = previousTitle,
                enabled = previousTitle != null,
                isPrevious = true,
                onClick = onPrevious,
                modifier = Modifier.weight(1f),
            )
            ReaderChapterButton(
                label = stringResource(R.string.workspace_reader_next_chapter),
                fileName = nextTitle,
                enabled = nextTitle != null,
                isPrevious = false,
                onClick = onNext,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun BoxScope.ReaderProgressOverlay(
    visible: Boolean,
    fileName: String,
    chapterIndex: Int,
    chapterCount: Int,
    progressLabel: String,
    sliderValue: Float,
    sliderRange: ClosedFloatingPointRange<Float>,
    sliderEnabled: Boolean,
    onSliderChange: (Float) -> Unit,
    onSliderFinished: () -> Unit,
    previousTitle: String?,
    nextTitle: String?,
    onPreviousChapter: () -> Unit,
    onNextChapter: () -> Unit,
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn() + slideInVertically { it / 2 },
        exit = fadeOut() + slideOutVertically { it / 2 },
        modifier = Modifier.align(Alignment.BottomCenter),
    ) {
        val amoled = LocalAmoledStrong.current
        val barColor = (if (amoled) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.surfaceContainer)
            .copy(alpha = 0.92f)
        val border = amoledOutlineBorder()
            ?: BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = barColor,
            contentColor = MaterialTheme.colorScheme.onSurface,
            tonalElevation = if (amoled) 0.dp else 4.dp,
            border = border,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp)
                .pointerInput(Unit) { detectTapGestures {} }
                .testTag("workspace_reader_progress_bar"),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    val headerText = if (chapterCount > 1 && chapterIndex >= 0) {
                        stringResource(R.string.workspace_reader_chapter, chapterIndex + 1, chapterCount)
                    } else fileName
                    Text(
                        text = headerText,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = progressLabel,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(start = 12.dp).testTag("workspace_reader_progress_label"),
                    )
                }

                Slider(
                    value = sliderValue.coerceIn(sliderRange.start, sliderRange.endInclusive),
                    onValueChange = onSliderChange,
                    onValueChangeFinished = onSliderFinished,
                    valueRange = sliderRange,
                    enabled = sliderEnabled,
                    modifier = Modifier.fillMaxWidth().testTag("workspace_reader_progress_slider"),
                )

                if (chapterCount > 1) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        ReaderChapterButton(
                            label = stringResource(R.string.workspace_reader_previous_chapter),
                            fileName = previousTitle,
                            enabled = previousTitle != null,
                            isPrevious = true,
                            onClick = onPreviousChapter,
                            modifier = Modifier.weight(1f).testTag("workspace_reader_prev_chapter"),
                        )
                        ReaderChapterButton(
                            label = stringResource(R.string.workspace_reader_next_chapter),
                            fileName = nextTitle,
                            enabled = nextTitle != null,
                            isPrevious = false,
                            onClick = onNextChapter,
                            modifier = Modifier.weight(1f).testTag("workspace_reader_next_chapter"),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ReaderChapterButton(
    label: String,
    fileName: String?,
    enabled: Boolean,
    isPrevious: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f),
            contentColor = MaterialTheme.colorScheme.onSurface,
            disabledContainerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.40f),
        ),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
        modifier = modifier,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (isPrevious) {
                Icon(HugeIcons.ArrowLeft01, contentDescription = null, modifier = Modifier.size(16.dp))
            }
            Column(
                modifier = Modifier.weight(1f),
                horizontalAlignment = if (isPrevious) Alignment.Start else Alignment.End,
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = fileName ?: stringResource(R.string.workspace_reader_no_chapter),
                    style = MaterialTheme.typography.labelSmall,
                    color = LocalContentColor.current.copy(alpha = 0.72f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (!isPrevious) {
                Icon(HugeIcons.ArrowRight01, contentDescription = null, modifier = Modifier.size(16.dp))
            }
        }
    }
}

@Composable
private fun ChapterTurn(title: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(title, style = MaterialTheme.typography.titleMedium,
            color = LocalReadingColors.current?.ink ?: MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Reading text with Markdown headings bold and a little larger, quoted text in [quoted] (when specified); everything else in the body style. */
internal fun buildReaderDocument(content: String, markdown: Boolean, style: TextStyle, quoted: Color): ReaderDocument =
    buildReaderDocument(readingLines(content, markdown), style, quoted)

internal fun buildReaderDocument(
    lines: List<ReaderLine>,
    style: TextStyle,
    quoted: Color,
    checkCancelled: () -> Unit = {},
): ReaderDocument {
    val lineCount = lines.size
    var totalChars = (lineCount - 1).coerceAtLeast(0)
    for (i in 0 until lineCount) totalChars += lines[i].text.length
    val sb = StringBuilder(totalChars)
    val lineStarts = IntArray(lineCount)
    val lineEnds = IntArray(lineCount)
    val lineRanges = ArrayList<IntRange>(lineCount)
    val code = ArrayList<WorkspaceMarkdownSpan>()
    val spanStyles = ArrayList<AnnotatedString.Range<SpanStyle>>()
    val h12Style = SpanStyle(
        fontWeight = FontWeight.Bold,
        fontSize = if (style.fontSize.isSpecified) 1.3f * style.fontSize else 18.sp,
    )
    val hOtherStyle = SpanStyle(
        fontWeight = FontWeight.Bold,
        fontSize = if (style.fontSize.isSpecified) 1.15f * style.fontSize else 18.sp,
    )
    for (index in 0 until lineCount) {
        if (index and 255 == 0) checkCancelled()
        val line = lines[index]
        val start = sb.length
        val lineCode = line.code
        for (cIdx in lineCode.indices) {
            val r = lineCode[cIdx]
            code.add(WorkspaceMarkdownSpan(start + r.first, start + r.last + 1, WorkspaceMarkdownStyle.CODE))
        }
        sb.append(line.text)
        val end = sb.length
        if (line.heading > 0) {
            spanStyles.add(AnnotatedString.Range(if (line.heading <= 2) h12Style else hOtherStyle, start, end))
        }
        lineStarts[index] = start
        lineEnds[index] = end
        lineRanges.add(start until end)
        if (index < lineCount - 1) sb.append('\n')
    }
    val fullText = sb.toString()
    if (quoted.isSpecified) {
        checkCancelled()
        val quotedStyle = SpanStyle(color = quoted)
        val quotedSpans = workspaceQuotedSpans(fullText, code)
        spanStyles.ensureCapacity(spanStyles.size + quotedSpans.size)
        for (q in quotedSpans) {
            spanStyles.add(AnnotatedString.Range(quotedStyle, q.start, q.end, tag = "quote"))
        }
    }
    return ReaderDocument(
        text = AnnotatedString(text = fullText, spanStyles = spanStyles),
        lineRanges = lineRanges,
        lineStarts = lineStarts,
        lineEnds = lineEnds,
    )
}

internal const val READER_CHUNK_PAGINATION_THRESHOLD = 12_288
internal const val READER_TARGET_CHUNK_CHARS = 8_192

internal fun buildReaderParagraphChunks(
    lineStarts: IntArray,
    lineEnds: IntArray,
    targetChunkChars: Int = READER_TARGET_CHUNK_CHARS,
): List<IntRange> {
    if (lineStarts.isEmpty()) return emptyList()
    val chunks = ArrayList<IntRange>()
    var pStart = 0
    for (p in lineStarts.indices) {
        val spanChars = lineEnds[p] - lineStarts[pStart]
        if (spanChars >= targetChunkChars || p == lineStarts.lastIndex) {
            chunks.add(pStart..p)
            pStart = p + 1
        }
    }
    if (pStart <= lineStarts.lastIndex) {
        chunks.add(pStart..lineStarts.lastIndex)
    }
    return chunks
}

internal fun packMeasuredLinesIntoPages(
    lineStarts: IntArray,
    lineHeights: FloatArray,
    textLength: Int,
    pageHeightPx: Int,
): List<IntRange> {
    if (textLength <= 0 || lineStarts.isEmpty()) return listOf(0 until 0)
    val pageStarts = ArrayList<Int>()
    pageStarts.add(0)
    var lastPageStart = 0
    var accHeight = 0f
    for (line in lineStarts.indices) {
        val start = lineStarts[line]
        val h = lineHeights[line]
        if (accHeight + h > pageHeightPx && start > lastPageStart) {
            pageStarts.add(start)
            lastPageStart = start
            accHeight = h
        } else {
            accHeight += h
        }
    }
    return List(pageStarts.size) { index ->
        pageStarts[index] until (pageStarts.getOrNull(index + 1) ?: textLength)
    }
}

/**
 * Page ranges (character offsets, inclusive) of [document] laid out at [width] × [height] px: each
 * page starts on a line start and holds the lines that fit, so a page re-laid out alone wraps the
 * same. Chapters above [READER_CHUNK_PAGINATION_THRESHOLD] measure paragraph-aligned half-open
 * slices `[lineStarts[pStart], lineEnds[pEnd])` in parallel (`Semaphore(4)`).
 */
private suspend fun paginateDocument(
    measurer: TextMeasurer,
    document: ReaderDocument,
    style: TextStyle,
    width: Int,
    height: Int,
): List<IntRange> {
    val text = document.text
    if (text.isEmpty()) return listOf(0 until 0)
    if (text.length <= READER_CHUNK_PAGINATION_THRESHOLD || document.lineStarts.size <= 1) {
        currentCoroutineContext().ensureActive()
        val layout = measurer.measure(text, style, constraints = Constraints(maxWidth = width), skipCache = true)
        val lineCount = layout.lineCount
        val starts = IntArray(lineCount) { layout.getLineStart(it) }
        val heights = FloatArray(lineCount) { layout.getLineBottom(it) - layout.getLineTop(it) }
        return packMeasuredLinesIntoPages(starts, heights, text.length, height)
    }
    val chunks = buildReaderParagraphChunks(document.lineStarts, document.lineEnds)
    val semaphore = Semaphore(permits = 4)
    val measuredChunks = coroutineScope {
        chunks.map { pRange ->
            async(Dispatchers.Default) {
                semaphore.withPermit {
                    ensureActive()
                    val chunkStart = document.lineStarts[pRange.first]
                    val chunkEnd = document.lineEnds[pRange.last]
                    val slice = text.subSequence(chunkStart, chunkEnd)
                    val layout = measurer.measure(
                        text = slice,
                        style = style,
                        constraints = Constraints(maxWidth = width),
                        skipCache = true,
                    )
                    ensureActive()
                    val count = layout.lineCount
                    val starts = IntArray(count) { chunkStart + layout.getLineStart(it) }
                    val heights = FloatArray(count) { layout.getLineBottom(it) - layout.getLineTop(it) }
                    starts to heights
                }
            }
        }.awaitAll()
    }
    val totalLines = measuredChunks.sumOf { it.first.size }
    val allStarts = IntArray(totalLines)
    val allHeights = FloatArray(totalLines)
    var cursor = 0
    for ((starts, heights) in measuredChunks) {
        starts.copyInto(allStarts, cursor)
        heights.copyInto(allHeights, cursor)
        cursor += starts.size
    }
    return packMeasuredLinesIntoPages(allStarts, allHeights, text.length, height)
}

internal fun sliderValueToPage(value: Float, pageCount: Int): Int {
    if (pageCount <= 1 || !value.isFinite()) return 0
    return value.roundToInt().coerceIn(0, pageCount - 1)
}

internal fun readerPagePercent(pageIndex: Int, pageCount: Int): Int {
    if (pageCount <= 1) return 100
    val clamped = pageIndex.coerceIn(0, pageCount - 1)
    return ((clamped + 1) * 100f / pageCount).roundToInt().coerceIn(0, 100)
}

internal fun readerScrollPercent(fraction: Float): Int {
    if (!fraction.isFinite()) return 0
    return (fraction.coerceIn(0f, 1f) * 100f).roundToInt().coerceIn(0, 100)
}

internal fun pageForCharOffset(ranges: List<IntRange>, charOffset: Int): Int {
    if (ranges.isEmpty() || charOffset <= 0) return 0
    return ranges.indexOfLast { it.first <= charOffset }.coerceIn(0, ranges.lastIndex)
}

internal fun lineIndexForCharOffset(lineRanges: List<IntRange>, charOffset: Int): Int {
    if (lineRanges.isEmpty() || charOffset <= 0) return 0
    return lineRanges.indexOfLast { it.first <= charOffset }.coerceIn(0, lineRanges.lastIndex)
}

internal fun cumulativeWeights(weights: IntArray): IntArray {
    val result = IntArray(weights.size)
    var sum = 0
    for (i in weights.indices) {
        result[i] = sum
        sum += weights[i]
    }
    return result
}

private fun estimateVisibleWeight(layoutInfo: LazyListLayoutInfo, lineWeights: IntArray): Float {
    val visible = layoutInfo.visibleItemsInfo
    var firstIdx = -1
    var lastIdx = -1
    for (i in visible.indices) {
        val item = visible[i]
        if (item.index in lineWeights.indices) {
            if (firstIdx < 0) firstIdx = i
            lastIdx = i
        }
    }
    if (firstIdx < 0) return 0f
    val first = visible[firstIdx]
    val last = visible[lastIdx]
    val firstTopClip = (layoutInfo.viewportStartOffset - first.offset).coerceIn(0, first.size)
    val firstRatio = if (first.size > 0) 1f - firstTopClip.toFloat() / first.size else 1f
    val lastVisiblePx = (layoutInfo.viewportEndOffset - last.offset).coerceIn(0, last.size)
    val lastRatio = if (last.size > 0) lastVisiblePx.toFloat() / last.size else 1f
    if (first.index == last.index) {
        return ((firstRatio + lastRatio - 1f).coerceIn(0f, 1f)) * lineWeights[first.index]
    }
    var mid = 0
    for (i in (first.index + 1) until last.index) mid += lineWeights[i]
    return firstRatio * lineWeights[first.index] + mid + lastRatio * lineWeights[last.index]
}

private fun verticalScrollFraction(
    layoutInfo: LazyListLayoutInfo,
    lineWeights: IntArray,
    cumStarts: IntArray,
    totalWeight: Int,
): Float {
    if (lineWeights.isEmpty() || totalWeight <= 0) return 1f
    val visible = layoutInfo.visibleItemsInfo
    var firstIdx = -1
    var lastIdx = -1
    var hasTrailingFooter = false
    for (i in visible.indices) {
        val idx = visible[i].index
        if (idx in lineWeights.indices) {
            if (firstIdx < 0) firstIdx = i
            lastIdx = i
        } else if (idx >= lineWeights.size) {
            hasTrailingFooter = true
        }
    }
    if (firstIdx < 0) return if (hasTrailingFooter) 1f else 0f
    val first = visible[firstIdx]
    val last = visible[lastIdx]
    return computeScrollFractionFromBounds(
        firstIndex = first.index,
        firstOffsetPx = first.offset,
        firstSizePx = first.size,
        lastIndex = last.index,
        lastOffsetPx = last.offset,
        lastSizePx = last.size,
        viewportStartPx = layoutInfo.viewportStartOffset,
        viewportEndPx = layoutInfo.viewportEndOffset,
        lineWeights = lineWeights,
        cumStarts = cumStarts,
        totalWeight = totalWeight,
    )
}

/**
 * Monotonic 0f..1f scroll progress through [lineWeights]: `before / (before + after)`, returning `1f`
 * when the whole chapter fits inside one viewport. Non-content items (index outside [lineWeights])
 * are ignored.
 */
internal fun verticalScrollFraction(
    visibleItems: List<VisibleReaderItem>,
    viewportStartPx: Int,
    viewportEndPx: Int,
    lineWeights: IntArray,
    cumStarts: IntArray,
    totalWeight: Int,
): Float {
    if (lineWeights.isEmpty() || totalWeight <= 0) return 1f
    var first: VisibleReaderItem? = null
    var last: VisibleReaderItem? = null
    var hasTrailingFooter = false
    for (i in visibleItems.indices) {
        val item = visibleItems[i]
        if (item.index in lineWeights.indices) {
            if (first == null) first = item
            last = item
        } else if (item.index >= lineWeights.size) {
            hasTrailingFooter = true
        }
    }
    if (first == null || last == null) return if (hasTrailingFooter) 1f else 0f
    return computeScrollFractionFromBounds(
        firstIndex = first.index,
        firstOffsetPx = first.offsetPx,
        firstSizePx = first.sizePx,
        lastIndex = last.index,
        lastOffsetPx = last.offsetPx,
        lastSizePx = last.sizePx,
        viewportStartPx = viewportStartPx,
        viewportEndPx = viewportEndPx,
        lineWeights = lineWeights,
        cumStarts = cumStarts,
        totalWeight = totalWeight,
    )
}

private fun computeScrollFractionFromBounds(
    firstIndex: Int,
    firstOffsetPx: Int,
    firstSizePx: Int,
    lastIndex: Int,
    lastOffsetPx: Int,
    lastSizePx: Int,
    viewportStartPx: Int,
    viewportEndPx: Int,
    lineWeights: IntArray,
    cumStarts: IntArray,
    totalWeight: Int,
): Float {
    val topClipPx = (viewportStartPx - firstOffsetPx).coerceIn(0, firstSizePx)
    val topRatio = if (firstSizePx > 0) topClipPx.toFloat() / firstSizePx else 0f
    val before = (cumStarts[firstIndex] + topRatio * lineWeights[firstIndex]).coerceIn(0f, totalWeight.toFloat())

    val bottomVisiblePx = (viewportEndPx - lastOffsetPx).coerceIn(0, lastSizePx)
    val bottomRatio = if (lastSizePx > 0) bottomVisiblePx.toFloat() / lastSizePx else 1f
    val bottomWeight = (cumStarts[lastIndex] + bottomRatio * lineWeights[lastIndex]).coerceIn(before, totalWeight.toFloat())
    val after = (totalWeight - bottomWeight).coerceAtLeast(0f)

    val denom = before + after
    return if (denom <= 0f) 1f else (before / denom).coerceIn(0f, 1f)
}

internal fun verticalScrollTarget(
    fraction: Float,
    lineWeights: IntArray,
    cumStarts: IntArray,
    totalWeight: Int,
    visibleWeightSpan: Float,
): Pair<Int, Float> {
    if (lineWeights.isEmpty() || fraction <= 0f) return 0 to 0f
    if (fraction >= 1f) return lineWeights.lastIndex to 1f
    val maxStart = (totalWeight - visibleWeightSpan.coerceAtLeast(0f)).coerceAtLeast(0f)
    val targetWeight = fraction.coerceIn(0f, 1f) * maxStart
    var idx = cumStarts.binarySearch(targetWeight.toInt())
    if (idx < 0) idx = (-idx - 2).coerceIn(0, lineWeights.lastIndex)
    // Adjust if binarySearch landed past or before decimal fractional weight.
    while (idx < lineWeights.lastIndex && cumStarts[idx + 1] <= targetWeight) idx++
    val weightInLine = (targetWeight - cumStarts[idx]).coerceAtLeast(0f)
    val lineFrac = (weightInLine / lineWeights[idx].coerceAtLeast(1)).coerceIn(0f, 1f)
    return idx to lineFrac
}
