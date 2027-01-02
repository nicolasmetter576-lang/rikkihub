package me.rerere.rikkihub.ui.components.richtext

import android.content.ClipData
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.HorizontalDivider
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.withAnnotation
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastForEach
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Download04
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.ui.components.table.DataTable
import me.rerere.rikkihub.ui.components.ui.LONG_LINE_CHARS
import me.rerere.rikkihub.ui.components.ui.LocalExportContext
import me.rerere.rikkihub.ui.components.ui.rememberLongLineText
import me.rerere.rikkihub.ui.pages.chat.LocalChatReadingPosition
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.components.ui.toast.ToasterState
import me.rerere.rikkihub.ui.components.ui.withLongLineParagraphs
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.modifier.onClick
import me.rerere.rikkihub.ui.theme.JetbrainsMono
import me.rerere.rikkihub.ui.theme.LocalAmoledStrong
import me.rerere.rikkihub.utils.toDp
import org.intellij.markdown.IElementType
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.LeafASTNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import org.intellij.markdown.parser.MarkdownParser
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.File
import java.io.IOException
import kotlin.time.Clock
import kotlin.uuid.Uuid
import me.rerere.rikkihub.ui.theme.LocalReadingColors
import me.rerere.rikkihub.ui.theme.ReadingTheme
import me.rerere.rikkihub.ui.theme.ReadingColors

private val flavour by lazy {
    GFMFlavourDescriptor(
        makeHttpsAutoLinks = true, useSafeLinks = true
    )
}

private const val SYNC_SETTLED_PARSE_LIMIT = 2_000
private const val STREAM_MARKDOWN_THROTTLE_MS = 36L

val THINKING_REGEX = Regex("<think>([\\s\\S]*?)(?:</think>|$)", RegexOption.DOT_MATCHES_ALL)
private val BREAK_LINE_REGEX = Regex("(?i)<br\\s*/?>")

private val LINE_ENDING_REGEX = Regex("\r\n?")

/** 解析器只认 \n 换行：CRLF 里残留的 \r 会让围栏行匹配不上（结尾的 ``` 不被当作闭合）。 */
internal fun normalizeMarkdownLineEndings(content: String): String =
    if ('\r' in content) content.replace(LINE_ENDING_REGEX, "\n") else content

// 预处理markdown内容
private fun preProcess(rawContent: String): String =
    normalizeLatexDelimiters(normalizeMarkdownLineEndings(rawContent), collapseBlockLineBreaks = true)

@Preview(showBackground = true)
@Composable
private fun MarkdownPreview() {
    MaterialTheme {
        CompositionLocalProvider(LocalSettings provides Settings()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                MarkdownBlock(
                    content = "Hi there!", modifier = Modifier.background(Color.Red)
                )
                MarkdownBlock(
                    content = """
                    ### 🌍 This is Markdown Test This Markdown Test
                    1. How many roads must a man walk down
                        * the slings and arrows of outrageous fortune, Or to take arms against a sea of troubles,
                        * by opposing end them.
                            * How many times must a man look up, Before he can see the sky?
                            * How many times $ f(x) = \sum_{n=0}^{\infty} \frac{f^{(n)}(a)}{n!}(x-a)^n$
                    2. How many times must a man look up, Before he can see the sky?

                    * [ ] Before they're allowed to be free? Yes, 'n' how many times can a man turn his head
                    * [x] Before they're allowed to be free? Yes, 'n' how many times can a man turn his head

                    4. For in that sleep of death what dreams may come [citation](1)

                    This is Markdown Test, This <br/> is Markdown Test.
                    ha<br/>ha

                    ***
                    This is Markdown Test, This is Markdown Test.

                    | Name | Age | Address | Email | Job | Homepage |
                    | ---- | --- | ------- | ----- | --- | -------- |
                    | John | 25  | New York | john@example.com | Software Engineer | john.com |
                    | Jane | 26  | London   | jane@example.com | Data Scientist | jane.com |

                    ## HTML Escaping
                    This is a &gt;  test
                """.trimIndent()
                )
            }
        }
    }
}

internal data class MarkdownParseResult(
    val preprocessed: String,
    val astTree: ASTNode,
    val hasHtml: Boolean,
    val htmlDocument: Document? = null,
    val htmlPlan: HtmlRenderPlan? = null,
    val tablePlans: Map<Int, TablePlan> = emptyMap(),
)

internal object SettledMarkdownAstCache {
    private const val MAX_CHARS = 512_000
    private const val MAX_ENTRY_CHARS = 32_000
    private val lock = Any()
    private var currentChars = 0
    private val map = LinkedHashMap<String, MarkdownParseResult>(64, 0.75f, true)

    fun get(key: String): MarkdownParseResult? = synchronized(lock) {
        map[key]
    }

    fun put(key: String, value: MarkdownParseResult) {
        if (key.length > MAX_ENTRY_CHARS) return
        val weight = key.length.coerceAtLeast(1)
        synchronized(lock) {
            if (map.put(key, value) == null) {
                currentChars += weight
            }
            val iterator = map.entries.iterator()
            while (currentChars > MAX_CHARS && iterator.hasNext()) {
                val eldest = iterator.next()
                currentChars -= eldest.key.length.coerceAtLeast(1)
                iterator.remove()
            }
        }
    }

    fun clear() = synchronized(lock) {
        map.clear()
        currentChars = 0
    }
}

private fun ASTNode.containsHtml(): Boolean {
    if (type == MarkdownElementTypes.HTML_BLOCK || type == MarkdownTokenTypes.HTML_TAG) return true
    return children.any { it.containsHtml() }
}

internal fun parseMarkdown(content: String): MarkdownParseResult {
    val preprocessed = preProcess(content)
    val astTree = MarkdownParser(flavour).buildMarkdownTreeFromString(preprocessed)
    val hasHtml = astTree.containsHtml()
    val htmlDocument = if (hasHtml) {
        val html = generateMarkdownHtml(
            content = content,
            parsed = MarkdownParseResult(preprocessed = preprocessed, astTree = astTree, hasHtml = true),
        )
        Jsoup.parse(html)
    } else {
        null
    }
    val htmlPlan = htmlDocument?.let { buildHtmlRenderPlan(it) }
    val tablePlans = if (hasHtml) emptyMap() else buildTablePlans(astTree, preprocessed, baseOffset = 0)
    return MarkdownParseResult(
        preprocessed = preprocessed,
        astTree = astTree,
        hasHtml = hasHtml,
        htmlDocument = htmlDocument,
        htmlPlan = htmlPlan,
        tablePlans = tablePlans,
    )
}

internal data class ParsedMarkdownSnapshot(
    val source: String,
    val result: MarkdownParseResult,
)

/**
 * 选取当前可安全渲染的 Markdown 快照：
 * - 同步/缓存命中当前 [content] 优先；
 * - 异步结果精确匹配 [content] 直接复用；
 * - 仅在流式追加阶段允许复用前缀帧（避免节流间隔闪烁回纯文本）；
 * - 切分支、编辑、缩短或解析失败时返回 null，退回纯文本，不残留旧分支内容。
 */
internal fun resolveMarkdownSnapshot(
    content: String,
    isStreaming: Boolean,
    syncParsed: MarkdownParseResult?,
    asyncSnapshot: ParsedMarkdownSnapshot?,
): ParsedMarkdownSnapshot? {
    if (syncParsed != null) return ParsedMarkdownSnapshot(content, syncParsed)
    val cached = asyncSnapshot ?: return null
    if (cached.source == content) return cached
    if (isStreaming && cached.source.isNotEmpty() && content.startsWith(cached.source)) return cached
    return null
}

// ---- U4: StreamDocument conservative incremental top-level block parser ----

internal val LocalMarkdownOwner = compositionLocalOf<Any?> { null }

private val ATX_HEADING_TYPES = setOf(
    MarkdownElementTypes.ATX_1,
    MarkdownElementTypes.ATX_2,
    MarkdownElementTypes.ATX_3,
    MarkdownElementTypes.ATX_4,
    MarkdownElementTypes.ATX_5,
    MarkdownElementTypes.ATX_6,
)

internal data class StreamFrame(
    val owner: Any,
    val seq: Long,
    val source: String,
    val streaming: Boolean,
)

internal data class StreamRenderBlock(
    val rawStart: Int,
    val rawEnd: Int,
    val normalizedStart: Int,
    val normalizedEnd: Int,
    val localText: String,
    val node: ASTNode,
    val hasNext: Boolean,
    val plainText: String? = null,
    val tablePlans: Map<Int, TablePlan> = emptyMap(),
) {
    val absoluteStart: Int get() = normalizedStart + node.startOffset
    val absoluteEnd: Int get() = normalizedStart + node.endOffset
}

internal data class StreamRenderPlan(
    val owner: Any,
    val seq: Long,
    val source: String,
    val normalizedSource: String,
    val hasHtml: Boolean,
    val fullResult: MarkdownParseResult?,
    val blocks: List<StreamRenderBlock>,
    val incrementalUsed: Boolean,
    val parsedCharsThisStep: Int,
)

private fun countTripleBackticks(text: String): Int {
    var count = 0
    var idx = text.indexOf("```")
    while (idx >= 0) {
        count++
        idx = text.indexOf("```", idx + 3)
    }
    return count
}

private fun hasOddBackticksOnAnyLine(text: String): Boolean {
    var lineBackticks = 0
    for (i in text.indices) {
        when (text[i]) {
            '\n', '\r' -> {
                if (lineBackticks % 2 != 0) return true
                lineBackticks = 0
            }
            '`' -> lineBackticks++
        }
    }
    return lineBackticks % 2 != 0
}

private fun hasPotentialLinkOrFootnoteDefinition(source: String, fromIndex: Int): Boolean {
    var i = fromIndex.coerceIn(0, source.length)
    while (i < source.length) {
        val lineEnd = source.indexOf('\n', i).let { if (it < 0) source.length else it }
        var p = i
        var spaces = 0
        while (p < lineEnd && source[p] == ' ' && spaces < 4) {
            p++
            spaces++
        }
        if (spaces < 4 && p < lineEnd && source[p] == '[') {
            val close = source.indexOf("]:", p + 1)
            if (close in (p + 1) until lineEnd) return true
        }
        i = lineEnd + 1
    }
    return false
}

/**
 * Maps a normalized character count [normalizedCut] back to a raw character offset in [raw],
 * assuming only `\r\n` / `\r` -> `\n` normalization occurred in `[0, normalizedCut)`.
 * Returns -1 if cutting here would split `\r\n`, a UTF-16 surrogate pair, or if `preProcess` differs.
 */
private fun rawOffsetForNormalizedCut(raw: String, normalizedPrefix: String): Int {
    val targetNormLen = normalizedPrefix.length
    var rawIdx = 0
    var normIdx = 0
    while (normIdx < targetNormLen && rawIdx < raw.length) {
        val ch = raw[rawIdx]
        if (ch == '\r') {
            rawIdx += if (rawIdx + 1 < raw.length && raw[rawIdx + 1] == '\n') 2 else 1
            normIdx++
        } else {
            rawIdx++
            normIdx++
        }
    }
    if (normIdx != targetNormLen) return -1
    // Never split between \r and \n or inside a UTF-16 surrogate pair.
    if (rawIdx > 0 && rawIdx < raw.length) {
        if (raw[rawIdx - 1] == '\r' && raw[rawIdx] == '\n') return -1
        if (raw[rawIdx - 1].isHighSurrogate() && raw[rawIdx].isLowSurrogate()) return -1
    }
    if (preProcess(raw.substring(0, rawIdx)) != normalizedPrefix) return -1
    return rawIdx
}

private fun isSealableTopLevelNode(node: ASTNode, text: String): Boolean {
    if (node.type != MarkdownElementTypes.PARAGRAPH && node.type !in ATX_HEADING_TYPES) return false
    val slice = text.substring(node.startOffset, node.endOffset)
    if (slice.isEmpty()) return false
    if ("```" in slice || "~~~" in slice || "\$\$" in slice || "\\(" in slice || "\\[" in slice) return false
    if ("]:" in slice) return false
    if (slice.endsWith("\\")) return false
    if (hasOddBackticksOnAnyLine(slice)) return false
    if (node.findChildOfTypeRecursive(
            MarkdownElementTypes.HTML_BLOCK,
            MarkdownTokenTypes.HTML_TAG,
            MarkdownElementTypes.LINK_DEFINITION,
            MarkdownElementTypes.FULL_REFERENCE_LINK,
            MarkdownElementTypes.SHORT_REFERENCE_LINK,
        ) != null
    ) return false
    return true
}

private fun countNewlinesBetween(text: String, start: Int, end: Int): Int {
    var count = 0
    for (i in start.coerceAtLeast(0) until end.coerceAtMost(text.length)) {
        if (text[i] == '\n') count++
    }
    return count
}

private fun buildBlocksFromAst(
    astTree: ASTNode,
    normalized: String,
    rawStartBase: Int,
    rawEndBase: Int,
    normStartBase: Int,
    tablePlans: Map<Int, TablePlan>,
): List<StreamRenderBlock> {
    val children = astTree.children
    if (children.isEmpty()) return emptyList()
    val lastChild = children.last()
    val blocks = ArrayList<StreamRenderBlock>(children.size)
    for (child in children) {
        if (child.type == MarkdownTokenTypes.EOL && child.children.isEmpty()) continue
        val leaf = if (child.type == MarkdownElementTypes.PARAGRAPH) child.children.singleOrNull() else null
        val plainText = if (leaf is LeafASTNode && leaf.type == MarkdownTokenTypes.TEXT) {
            leaf.getTextInNode(normalized)
        } else {
            null
        }
        val childTables = if (child.type == GFMElementTypes.TABLE) {
            tablePlans[child.startOffset]?.let { mapOf(child.startOffset to it) } ?: emptyMap()
        } else if (tablePlans.isNotEmpty() && child.findChildOfTypeRecursive(GFMElementTypes.TABLE) != null) {
            tablePlans
        } else {
            emptyMap()
        }
        blocks.add(
            StreamRenderBlock(
                rawStart = rawStartBase,
                rawEnd = rawEndBase,
                normalizedStart = normStartBase,
                normalizedEnd = normStartBase + child.endOffset,
                localText = normalized,
                node = child,
                hasNext = child !== lastChild,
                plainText = plainText,
                tablePlans = childTables,
            )
        )
    }
    return blocks
}

internal fun renderPlanFromParseResult(
    owner: Any,
    seq: Long,
    source: String,
    parsed: MarkdownParseResult,
    parsedCharsThisStep: Int = source.length,
): StreamRenderPlan {
    val blocks = if (parsed.hasHtml) {
        emptyList()
    } else {
        buildBlocksFromAst(
            astTree = parsed.astTree,
            normalized = parsed.preprocessed,
            rawStartBase = 0,
            rawEndBase = source.length,
            normStartBase = 0,
            tablePlans = parsed.tablePlans,
        )
    }
    return StreamRenderPlan(
        owner = owner,
        seq = seq,
        source = source,
        normalizedSource = parsed.preprocessed,
        hasHtml = parsed.hasHtml,
        fullResult = parsed,
        blocks = blocks,
        incrementalUsed = false,
        parsedCharsThisStep = parsedCharsThisStep,
    )
}

internal class StreamDocument {
    private var lastOwner: Any? = null
    private var lastRawSource: String = ""
    private var lastPlan: StreamRenderPlan? = null
    private var lastWasStreaming: Boolean = false

    private val sealedBlocks = ArrayList<StreamRenderBlock>()
    private var sealedNormalizedPrefix: StringBuilder = StringBuilder()
    private var sealedTripleBackticks: Int = 0
    private var sealedHasLatexRisk: Boolean = false
    private var sealedHasBracket: Boolean = false

    private var verifyRawStart: Int = 0
    private var verifyNormStart: Int = 0
    private var verifyNodeType: IElementType? = null
    private var verifyStartOffsetInWindow: Int = 0
    private var verifyEndOffsetInWindow: Int = 0
    private var verifyNodeText: String? = null

    fun reset() {
        lastOwner = null
        lastRawSource = ""
        lastPlan = null
        lastWasStreaming = false
        clearFrontier()
    }

    private fun clearFrontier() {
        sealedBlocks.clear()
        sealedNormalizedPrefix.setLength(0)
        sealedTripleBackticks = 0
        sealedHasLatexRisk = false
        sealedHasBracket = false
        verifyRawStart = 0
        verifyNormStart = 0
        verifyNodeType = null
        verifyStartOffsetInWindow = 0
        verifyEndOffsetInWindow = 0
        verifyNodeText = null
    }

    fun advance(frame: StreamFrame): StreamRenderPlan {
        val sameOwner = lastOwner == frame.owner
        if (!frame.streaming) {
            // Settled: always verify/run full parseMarkdown or hit SettledMarkdownAstCache.
            if (sameOwner && !lastWasStreaming && lastRawSource == frame.source && lastPlan != null) {
                return lastPlan!!.copy(seq = frame.seq, parsedCharsThisStep = 0)
            }
            clearFrontier()
            val cached = SettledMarkdownAstCache.get(frame.source)
            val parsed = cached ?: parseMarkdown(frame.source).also {
                SettledMarkdownAstCache.put(frame.source, it)
            }
            val plan = renderPlanFromParseResult(
                owner = frame.owner,
                seq = frame.seq,
                source = frame.source,
                parsed = parsed,
                parsedCharsThisStep = if (cached != null) 0 else frame.source.length,
            )
            lastOwner = frame.owner
            lastRawSource = frame.source
            lastPlan = plan
            lastWasStreaming = false
            return plan
        }

        // Identical streaming input -> zero reparse.
        if (sameOwner && lastWasStreaming && lastRawSource == frame.source && lastPlan != null) {
            return lastPlan!!.copy(seq = frame.seq, parsedCharsThisStep = 0)
        }

        val canTryIncremental = sameOwner &&
            lastWasStreaming &&
            lastPlan?.hasHtml == false &&
            verifyNodeType != null &&
            frame.source.length > lastRawSource.length &&
            frame.source.startsWith(lastRawSource) &&
            !mustForceFullPreprocess(frame.source) &&
            !(sealedHasBracket && hasPotentialLinkOrFootnoteDefinition(frame.source, verifyRawStart))

        if (canTryIncremental) {
            val incremental = tryAdvanceIncremental(frame)
            if (incremental != null) {
                lastOwner = frame.owner
                lastRawSource = frame.source
                lastPlan = incremental
                lastWasStreaming = true
                return incremental
            }
        }

        return fullParseStreaming(frame)
    }

    private fun mustForceFullPreprocess(fullSource: String): Boolean {
        if ("\\(" !in fullSource && "\\[" !in fullSource) return false
        return sealedTripleBackticks % 2 != 0 || sealedHasLatexRisk
    }

    private fun tryAdvanceIncremental(frame: StreamFrame): StreamRenderPlan? {
        val windowRaw = frame.source.substring(verifyRawStart)
        val windowNorm = preProcess(windowRaw)
        val windowAst = MarkdownParser(flavour).buildMarkdownTreeFromString(windowNorm)
        if (windowAst.containsHtml()) return null

        val nonEol = windowAst.children.filter { !(it.type == MarkdownTokenTypes.EOL && it.children.isEmpty()) }
        val first = nonEol.firstOrNull() ?: return null
        if (first.type != verifyNodeType ||
            first.startOffset != verifyStartOffsetInWindow ||
            first.endOffset != verifyEndOffsetInWindow ||
            windowNorm.substring(first.startOffset, first.endOffset) != verifyNodeText
        ) {
            return null
        }

        return finalizeWindow(
            frame = frame,
            windowRaw = windowRaw,
            windowNorm = windowNorm,
            windowAst = windowAst,
            nonEol = nonEol,
            incrementalUsed = true,
            parsedCharsThisStep = windowRaw.length,
        )
    }

    private fun fullParseStreaming(frame: StreamFrame): StreamRenderPlan {
        clearFrontier()
        val parsed = parseMarkdown(frame.source)
        if (parsed.hasHtml) {
            val plan = renderPlanFromParseResult(
                owner = frame.owner,
                seq = frame.seq,
                source = frame.source,
                parsed = parsed,
                parsedCharsThisStep = frame.source.length,
            )
            lastOwner = frame.owner
            lastRawSource = frame.source
            lastPlan = plan
            lastWasStreaming = true
            return plan
        }

        val nonEol = parsed.astTree.children.filter { !(it.type == MarkdownTokenTypes.EOL && it.children.isEmpty()) }
        val plan = finalizeWindow(
            frame = frame,
            windowRaw = frame.source,
            windowNorm = parsed.preprocessed,
            windowAst = parsed.astTree,
            nonEol = nonEol,
            incrementalUsed = false,
            parsedCharsThisStep = frame.source.length,
            precomputedTablePlans = parsed.tablePlans,
        )
        lastOwner = frame.owner
        lastRawSource = frame.source
        lastPlan = plan
        lastWasStreaming = true
        return plan
    }

    private fun finalizeWindow(
        frame: StreamFrame,
        windowRaw: String,
        windowNorm: String,
        windowAst: ASTNode,
        nonEol: List<ASTNode>,
        incrementalUsed: Boolean,
        parsedCharsThisStep: Int,
        precomputedTablePlans: Map<Int, TablePlan>? = null,
    ): StreamRenderPlan {
        var curWindowRaw = windowRaw
        var curWindowNorm = windowNorm
        var curWindowAst = windowAst
        var curNonEol = nonEol
        var promotedAny = false

        // Conservatively seal top-level blocks while keeping at least a verification block + active tail.
        // Only seal blocks separated by a blank line that are proven normal PARAGRAPH or ATX headings
        // with zero cross-block syntax.
        while (curNonEol.size >= 3) {
            val cand = curNonEol[0]
            val next = curNonEol[1]
            if (!isSealableTopLevelNode(cand, curWindowNorm)) break
            if (!isSealableTopLevelNode(next, curWindowNorm)) break

            val nextLineStart = if (next.startOffset == 0) {
                0
            } else {
                curWindowNorm.lastIndexOf('\n', next.startOffset - 1) + 1
            }
            if (nextLineStart <= cand.endOffset) break
            if (countNewlinesBetween(curWindowNorm, cand.endOffset, nextLineStart) < 2) break

            val prefixBeforeNextNorm = curWindowNorm.substring(0, nextLineStart)
            val cutRaw = rawOffsetForNormalizedCut(curWindowRaw, prefixBeforeNextNorm)
            if (cutRaw <= 0) break

            // Re-parse the candidate in isolation to guarantee self-contained AST equivalence.
            val candLocalNorm = curWindowNorm.substring(0, cand.endOffset)
            val standaloneAst = MarkdownParser(flavour).buildMarkdownTreeFromString(candLocalNorm)
            val standaloneNonEol = standaloneAst.children.filter { !(it.type == MarkdownTokenTypes.EOL && it.children.isEmpty()) }
            val standaloneNode = standaloneNonEol.singleOrNull() ?: break
            if (standaloneNode.type != cand.type ||
                standaloneNode.startOffset != cand.startOffset ||
                standaloneNode.endOffset != cand.endOffset ||
                candLocalNorm.substring(standaloneNode.startOffset, standaloneNode.endOffset) !=
                curWindowNorm.substring(cand.startOffset, cand.endOffset)
            ) {
                break
            }

            val leaf = if (standaloneNode.type == MarkdownElementTypes.PARAGRAPH) {
                standaloneNode.children.singleOrNull()
            } else null
            val plainText = if (leaf is LeafASTNode && leaf.type == MarkdownTokenTypes.TEXT) {
                leaf.getTextInNode(candLocalNorm)
            } else null

            val blockRawStart = verifyRawStart
            val blockRawEnd = verifyRawStart + cutRaw
            sealedBlocks.add(
                StreamRenderBlock(
                    rawStart = blockRawStart,
                    rawEnd = blockRawEnd,
                    normalizedStart = verifyNormStart,
                    normalizedEnd = verifyNormStart + standaloneNode.endOffset,
                    localText = candLocalNorm,
                    node = standaloneNode,
                    hasNext = true, // Sealed prefix block always has a following blank line + next block.
                    plainText = plainText,
                    tablePlans = emptyMap(),
                )
            )

            sealedNormalizedPrefix.append(prefixBeforeNextNorm)
            val sealedRawSlice = curWindowRaw.substring(0, cutRaw)
            sealedTripleBackticks += countTripleBackticks(sealedRawSlice)
            if ("\\(" in sealedRawSlice || "\\[" in sealedRawSlice || sealedRawSlice.endsWith("\\")) {
                sealedHasLatexRisk = true
            }
            if ('[' in sealedRawSlice) {
                sealedHasBracket = true
            }

            verifyRawStart += cutRaw
            verifyNormStart += nextLineStart

            val nextWindowRaw = curWindowRaw.substring(cutRaw)
            val nextWindowNorm = curWindowNorm.substring(nextLineStart)
            // Verify that slicing preserves preProcess equivalence.
            if (preProcess(nextWindowRaw) != nextWindowNorm) {
                // Roll back cleanly to full parse without frontier.
                clearFrontier()
                val full = parseMarkdown(frame.source)
                return renderPlanFromParseResult(frame.owner, frame.seq, frame.source, full, parsedCharsThisStep)
            }
            val nextWindowAst = MarkdownParser(flavour).buildMarkdownTreeFromString(nextWindowNorm)
            if (nextWindowAst.containsHtml()) {
                clearFrontier()
                val full = parseMarkdown(frame.source)
                return renderPlanFromParseResult(frame.owner, frame.seq, frame.source, full, parsedCharsThisStep)
            }
            curWindowRaw = nextWindowRaw
            curWindowNorm = nextWindowNorm
            curWindowAst = nextWindowAst
            curNonEol = nextWindowAst.children.filter { !(it.type == MarkdownTokenTypes.EOL && it.children.isEmpty()) }
            promotedAny = true
        }

        // Record verification block for the next incremental advance if the window starts with a sealable block.
        val firstInWindow = curNonEol.firstOrNull()
        if (firstInWindow != null && curNonEol.size >= 2 && isSealableTopLevelNode(firstInWindow, curWindowNorm)) {
            verifyNodeType = firstInWindow.type
            verifyStartOffsetInWindow = firstInWindow.startOffset
            verifyEndOffsetInWindow = firstInWindow.endOffset
            verifyNodeText = curWindowNorm.substring(firstInWindow.startOffset, firstInWindow.endOffset)
        } else if (sealedBlocks.isEmpty() || promotedAny) {
            verifyNodeType = null
            verifyNodeText = null
        }

        val tailTablePlans = if (!promotedAny && precomputedTablePlans != null && verifyNormStart == 0) {
            precomputedTablePlans
        } else {
            buildTablePlans(curWindowAst, curWindowNorm, baseOffset = verifyNormStart)
        }
        val tailBlocks = buildBlocksFromAst(
            astTree = curWindowAst,
            normalized = curWindowNorm,
            rawStartBase = verifyRawStart,
            rawEndBase = frame.source.length,
            normStartBase = verifyNormStart,
            tablePlans = tailTablePlans,
        )

        val allBlocks = if (sealedBlocks.isEmpty()) {
            tailBlocks
        } else {
            ArrayList<StreamRenderBlock>(sealedBlocks.size + tailBlocks.size).apply {
                addAll(sealedBlocks)
                addAll(tailBlocks)
            }
        }
        val normalizedFull = if (sealedBlocks.isEmpty()) {
            curWindowNorm
        } else {
            sealedNormalizedPrefix.toString() + curWindowNorm
        }

        return StreamRenderPlan(
            owner = frame.owner,
            seq = frame.seq,
            source = frame.source,
            normalizedSource = normalizedFull,
            hasHtml = false,
            fullResult = null,
            blocks = allBlocks,
            incrementalUsed = incrementalUsed,
            parsedCharsThisStep = parsedCharsThisStep,
        )
    }
}

internal fun resolveStreamPlan(
    content: String,
    isStreaming: Boolean,
    syncPlan: StreamRenderPlan?,
    asyncPlan: StreamRenderPlan?,
): StreamRenderPlan? {
    if (syncPlan != null) return syncPlan
    val cached = asyncPlan ?: return null
    if (cached.source == content) return cached
    if (isStreaming && cached.source.isNotEmpty() && content.startsWith(cached.source)) return cached
    return null
}

// ---- U3a: Lightweight ReadingLines (releases TextLayoutResult / MultiParagraph) ----

internal class ReadingLines(
    val text: String,
    val constraintsMaxWidth: Int,
    val height: Int,
    val density: Float,
    val fontScale: Float,
    val starts: IntArray,
    val tops: FloatArray,
    val bottoms: FloatArray,
) {
    val lineCount: Int get() = starts.size

    fun getLineStart(line: Int): Int {
        if (starts.isEmpty()) return 0
        return starts[line.coerceIn(0, starts.lastIndex)]
    }

    fun getLineTop(line: Int): Float {
        if (tops.isEmpty()) return 0f
        return tops[line.coerceIn(0, tops.lastIndex)]
    }

    fun getLineBottom(line: Int): Float {
        if (bottoms.isEmpty()) return 0f
        return bottoms[line.coerceIn(0, bottoms.lastIndex)]
    }

    /**
     * Matches `TextLayoutResult.getLineForOffset(offset)` using `upperBound(starts, offset) - 1`,
     * accurately handling trailing empty lines after `\n`.
     */
    fun getLineForOffset(offset: Int): Int {
        if (starts.isEmpty()) return 0
        if (offset <= 0) return 0
        val target = offset.coerceAtMost(text.length)
        var low = 0
        var high = starts.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (starts[mid] <= target) {
                low = mid + 1
            } else {
                high = mid
            }
        }
        return (low - 1).coerceIn(0, starts.lastIndex)
    }

    /**
     * Matches `TextLayoutResult.getLineForVerticalPosition(vertical)`, handling line-spacing gaps
     * (`bottoms[i] <= y < tops[i + 1]`) by snapping cleanly to line `i`.
     */
    fun getLineForVerticalPosition(vertical: Float): Int {
        if (tops.isEmpty()) return 0
        if (vertical.isNaN() || vertical <= tops[0]) return 0
        if (vertical >= bottoms[bottoms.lastIndex]) return bottoms.lastIndex
        var low = 0
        var high = tops.lastIndex
        while (low <= high) {
            val mid = (low + high) ushr 1
            when {
                tops[mid] > vertical -> high = mid - 1
                bottoms[mid] <= vertical -> low = mid + 1
                else -> return mid
            }
        }
        return high.coerceIn(0, tops.lastIndex)
    }

    companion object {
        fun from(layout: TextLayoutResult): ReadingLines {
            val count = layout.lineCount
            val starts = IntArray(count) { layout.getLineStart(it) }
            val tops = FloatArray(count) { layout.getLineTop(it) }
            val bottoms = FloatArray(count) { layout.getLineBottom(it) }
            val input = layout.layoutInput
            return ReadingLines(
                text = input.text.text,
                constraintsMaxWidth = input.constraints.maxWidth,
                height = layout.size.height,
                density = input.density.density,
                fontScale = input.density.fontScale,
                starts = starts,
                tops = tops,
                bottoms = bottoms,
            )
        }
    }
}

// ---- U2: Activity-scoped CSV export host (LocalTableExport) ----

private const val TABLE_EXPORT_SPILL_BYTES = 64 * 1024
private const val TABLE_EXPORT_CACHE_DIR = "table-export"

internal data class TableExportPayload(
    val headers: List<String>,
    val rows: List<List<String>>,
    val suggestedFileName: String,
)

internal fun interface TableExporter {
    fun export(payload: TableExportPayload)
}

internal val LocalTableExport = compositionLocalOf<TableExporter?> { null }

internal class TableExportViewModel : ViewModel() {
    internal data class PendingExport(
        val token: String,
        val inlineCsv: String? = null,
        val tempFilePath: String? = null,
    )

    @Volatile
    private var pending: PendingExport? = null
    private val lock = Any()

    fun tryReserve(token: String): Boolean = synchronized(lock) {
        if (pending != null) return false
        pending = PendingExport(token = token)
        true
    }

    fun updateReserved(token: String, inlineCsv: String?, tempFilePath: String?) = synchronized(lock) {
        if (pending?.token == token) {
            pending = PendingExport(token = token, inlineCsv = inlineCsv, tempFilePath = tempFilePath)
        }
    }

    fun consumePending(): PendingExport? = synchronized(lock) {
        val current = pending
        pending = null
        current
    }

    fun clearIfToken(token: String): PendingExport? = synchronized(lock) {
        val current = pending
        if (current?.token == token) {
            pending = null
            current
        } else {
            null
        }
    }

    fun activeTempFilePath(): String? = pending?.tempFilePath
}

private fun cleanupTableExportDir(cacheDir: File, keepPath: String?) {
    val dir = File(cacheDir, TABLE_EXPORT_CACHE_DIR)
    if (!dir.isDirectory) return
    dir.listFiles()?.forEach { file ->
        if (file.absolutePath != keepPath) {
            runCatching { file.delete() }
        }
    }
}

private fun writeCsvSpillFile(cacheDir: File, token: String, bytes: ByteArray): File {
    val dir = File(cacheDir, TABLE_EXPORT_CACHE_DIR)
    if (!dir.exists()) dir.mkdirs()
    val tmp = File(dir, "$token.csv.tmp")
    val target = File(dir, "$token.csv")
    tmp.outputStream().use { it.write(bytes) }
    if (!tmp.renameTo(target)) {
        tmp.copyTo(target, overwrite = true)
        tmp.delete()
    }
    return target
}

@Composable
internal fun rememberTableExporter(toaster: ToasterState): TableExporter {
    val context = LocalContext.current.applicationContext
    val exportVm: TableExportViewModel = viewModel()
    val latestToaster by rememberUpdatedState(toaster)

    // Clean stale temporary CSV files from prior sessions while preserving any active pending file.
    LaunchedEffect(exportVm) {
        withContext(Dispatchers.IO) {
            cleanupTableExportDir(context.cacheDir, exportVm.activeTempFilePath())
        }
    }

    val createDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/csv")
    ) { uri: Uri? ->
        val pending = exportVm.consumePending() ?: return@rememberLauncherForActivityResult
        exportVm.viewModelScope.launch(Dispatchers.IO) {
            val tempFile = pending.tempFilePath?.let(::File)
            try {
                if (uri == null) return@launch
                val stream = context.contentResolver.openOutputStream(uri)
                    ?: throw IOException("Unable to open destination stream")
                stream.use { out ->
                    if (tempFile != null) {
                        tempFile.inputStream().use { input -> input.copyTo(out) }
                    } else {
                        out.write((pending.inlineCsv ?: "").toByteArray(Charsets.UTF_8))
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    latestToaster.show(
                        message = e.message?.takeIf { it.isNotBlank() } ?: context.getString(R.string.error_title_operation),
                        type = ToastType.Error,
                    )
                }
            } finally {
                tempFile?.let { runCatching { it.delete() } }
            }
        }
    }
    val latestLauncher by rememberUpdatedState(createDocumentLauncher)

    return remember(exportVm, context) {
        TableExporter { payload ->
            val frozenHeaders = payload.headers.toList()
            val frozenRows = payload.rows.map { it.toList() }
            val suggestedName = payload.suggestedFileName
            val token = Uuid.random().toString()
            if (!exportVm.tryReserve(token)) return@TableExporter

            exportVm.viewModelScope.launch(Dispatchers.IO) {
                var spilledFile: File? = null
                try {
                    val csv = buildTableCsv(frozenHeaders, frozenRows)
                    val bytes = csv.toByteArray(Charsets.UTF_8)
                    if (bytes.size > TABLE_EXPORT_SPILL_BYTES) {
                        spilledFile = writeCsvSpillFile(context.cacheDir, token, bytes)
                        exportVm.updateReserved(token, inlineCsv = null, tempFilePath = spilledFile.absolutePath)
                    } else {
                        exportVm.updateReserved(token, inlineCsv = csv, tempFilePath = null)
                    }
                    withContext(Dispatchers.Main) {
                        try {
                            latestLauncher.launch(suggestedName)
                        } catch (launchError: Exception) {
                            exportVm.clearIfToken(token)
                            spilledFile?.let { runCatching { it.delete() } }
                            latestToaster.show(
                                message = launchError.message?.takeIf { it.isNotBlank() }
                                    ?: context.getString(R.string.error_title_operation),
                                type = ToastType.Error,
                            )
                        }
                    }
                } catch (cancelled: CancellationException) {
                    exportVm.clearIfToken(token)
                    spilledFile?.let { runCatching { it.delete() } }
                    throw cancelled
                } catch (e: Exception) {
                    exportVm.clearIfToken(token)
                    spilledFile?.let { runCatching { it.delete() } }
                    withContext(Dispatchers.Main) {
                        latestToaster.show(
                            message = e.message?.takeIf { it.isNotBlank() }
                                ?: context.getString(R.string.error_title_operation),
                            type = ToastType.Error,
                        )
                    }
                }
            }
        }
    }
}

internal val LocalParagraphSpacingRatio = compositionLocalOf { 1f }

internal val LocalMessageShell = compositionLocalOf<ColorScheme?> { null }

@Composable
internal fun MessageTextTheme(paper: ReadingColors?, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalMessageShell provides if (paper == null) null else MaterialTheme.colorScheme) {
        ReadingTheme(paper, content)
    }
}

@Composable
internal fun OriginalBlockTheme(content: @Composable () -> Unit) {
    val shell = LocalMessageShell.current
    val ink = shell?.onSurface ?: LocalContentColor.current
    val text = LocalTextStyle.current
    MaterialTheme(colorScheme = shell ?: MaterialTheme.colorScheme) {
        CompositionLocalProvider(
            LocalContentColor provides ink,
            LocalTextStyle provides if (shell == null) text else text.copy(color = ink),
            LocalReadingColors provides null,
            LocalMessageShell provides null,
            content = content,
        )
    }
}

// Only the composed list item owns the layout objects. Drafts store offsets into displayed text.
internal class MessageTextLayout(val message: kotlin.uuid.Uuid) {
    var item: LayoutCoordinates? = null
    val paragraphs = mutableSetOf<Paragraph>()
    var revision by mutableIntStateOf(0)
    val parsing = mutableSetOf<Int>()

    inner class Paragraph(val part: Int, val start: Int, val sourceHash: Int) {
        var coordinates: LayoutCoordinates? = null
        var lines: ReadingLines? = null

        fun measured(layout: TextLayoutResult) {
            lines = ReadingLines.from(layout)
            revision++
        }
    }
}

@Composable
private fun rememberCombinedTextLayout(
    paragraph: MessageTextLayout.Paragraph?,
    markCallback: ((TextLayoutResult) -> Unit)?,
): (TextLayoutResult) -> Unit = remember(paragraph, markCallback) {
    when {
        paragraph == null && markCallback == null -> NoOpTextLayout
        paragraph == null -> markCallback!!
        markCallback == null -> paragraph::measured
        else -> { result ->
            paragraph.measured(result)
            markCallback(result)
        }
    }
}

internal val LocalMessageTextLayout = compositionLocalOf<MessageTextLayout?> { null }

private class ReadingBody(val layout: MessageTextLayout, val part: Int, val source: String)
private val LocalReadingBody = compositionLocalOf<ReadingBody?> { null }

@Composable
private fun rememberParagraphLayout(body: ReadingBody?, start: Int): MessageTextLayout.Paragraph? {
    if (body == null) return null
    val paragraph = remember(body, start) {
        body.layout.Paragraph(body.part, start, body.source.hashCode())
    }
    DisposableEffect(paragraph) {
        body.layout.paragraphs.add(paragraph)
        onDispose { body.layout.paragraphs.remove(paragraph) }
    }
    return paragraph
}

@Composable
internal fun ChatMessageBody(
    content: String,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    onClickCitation: (String) -> Unit = {},
    isStreaming: Boolean = false,
    readingPart: Int? = null,
    owner: Any? = null,
) {
    val display = LocalSettings.current.displaySetting
    val layout = LocalMessageTextLayout.current
    val body = remember(layout, readingPart, content, isStreaming) {
        if (layout != null && readingPart != null && !isStreaming) ReadingBody(layout, readingPart, content) else null
    }
    val bodyStyle = style.copy(
        color = if (LocalMessageShell.current == null) style.color else MaterialTheme.colorScheme.onSurface,
        fontWeight = FontWeight(display.chatFontWeight),
        lineHeight = style.lineHeight * display.chatLineHeightRatio,
        letterSpacing = if (display.chatLetterSpacingSp == 0f) {
            style.letterSpacing
        } else {
            val base = if (style.letterSpacing.isSp) style.letterSpacing.value else 0f
            (base + display.chatLetterSpacingSp).sp
        },
    )
    if (display.renderChatMarkdown) {
        CompositionLocalProvider(
            LocalParagraphSpacingRatio provides display.chatParagraphSpacingRatio,
            LocalReadingBody provides body,
        ) {
            MarkdownBlock(
                content = content,
                modifier = modifier,
                style = bodyStyle,
                onClickCitation = onClickCitation,
                isStreaming = isStreaming,
                owner = owner,
            )
        }
    } else {
        PlainBody(content, modifier, bodyStyle, body)
    }
}

@Composable
private fun PlainBody(content: String, modifier: Modifier, style: TextStyle, body: ReadingBody?) {
    val paragraph = rememberParagraphLayout(body, -1)
    val quoteStyle = rememberQuotedTextStyle()
    val findStyle = rememberFindHighlightStyle()
    val text = remember(content, quoteStyle, findStyle) {
        AnnotatedString(content).withQuotedTextHighlight(quoteStyle).withFindHighlight(findStyle)
            .withLongLineParagraphs()
    }
    val block = rememberTextBlock(text, -1)
    val onTextLayout = rememberCombinedTextLayout(paragraph, block.onTextLayoutCallback)
    Text(
        text = block.text,
        style = style,
        modifier = modifier.padding(horizontal = 4.dp).trackPosition(paragraph).then(block.modifier),
        onTextLayout = onTextLayout,
    )
}

/** 有超长行的正文按纯文本分段显示。围栏代码由代码块自己分段，内嵌图片的数据不当文字排版，都不算在内。 */
internal fun hasLongProseLine(content: String): Boolean {
    if (content.length <= LONG_LINE_CHARS) return false
    var fence: String? = null
    var start = 0
    while (start < content.length) {
        val end = content.indexOf('\n', start).let { if (it < 0) content.length else it }
        if (end - start > LONG_LINE_CHARS) {
            if (fence == null && end - start - inlineImageChars(content, start, end) > LONG_LINE_CHARS) return true
        } else {
            // 引用和列表里的围栏前面还有标记
            val line = content.substring(start, end).trim().trimStart('>', '-', '*', '+', ' ', '\t')
            val open = fence
            if (open != null) {
                if (line.length >= open.length && line.startsWith(open) && line.all { it == open[0] }) fence = null
            } else if (line.startsWith("```") || line.startsWith("~~~")) {
                val marker = line.takeWhile { it == line[0] }
                if (marker[0] == '~' || '`' !in line.substring(marker.length)) fence = marker
            }
        }
        start = end + 1
    }
    return false
}

private fun inlineImageChars(content: String, start: Int, end: Int): Int {
    var total = 0
    var at = content.indexOf("data:image/", start)
    while (at in start until end) {
        var stop = at
        while (stop < end && !content[stop].isWhitespace() && content[stop] !in ")\"'>") stop++
        val embedded = content.startsWith("](", at - 2) || content.startsWith("src=", at - 5)
        if (stop < end && embedded) total += stop - at
        at = content.indexOf("data:image/", stop)
    }
    return total
}

@Composable
private fun ParsedMarkdownContent(
    parsed: MarkdownParseResult,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    onClickCitation: (String) -> Unit = {},
    body: ReadingBody? = null,
) {
    if (parsed.hasHtml) {
        MarkdownNew(
            content = parsed.preprocessed,
            modifier = modifier,
            style = style,
            onClickCitation = onClickCitation,
            parsed = parsed,
        )
    } else {
        ProvideTextStyle(style) {
            Column(
                modifier = modifier.padding(horizontal = 4.dp)
            ) {
                val children = parsed.astTree.children
                val lastChild = children.lastOrNull()
                children.fastForEach { child ->
                    if (child.type == MarkdownTokenTypes.EOL && child.children.isEmpty()) return@fastForEach
                    val leaf = if (child.type == MarkdownElementTypes.PARAGRAPH) child.children.singleOrNull() else null
                    if (leaf is LeafASTNode && leaf.type == MarkdownTokenTypes.TEXT) {
                        PlainParagraph(leaf.getTextInNode(parsed.preprocessed), child !== lastChild, body, child.startOffset)
                    } else if (child.type == MarkdownElementTypes.PARAGRAPH) {
                        Paragraph(
                            node = child,
                            content = parsed.preprocessed,
                            onClickCitation = onClickCitation,
                            modifier = Modifier,
                            body = body,
                            baseOffset = 0,
                            hasNextOverride = child !== lastChild,
                        )
                    } else {
                        MarkdownNode(
                            node = child,
                            content = parsed.preprocessed,
                            onClickCitation = onClickCitation,
                            baseOffset = 0,
                            hasNextOverride = child !== lastChild,
                            tablePlans = parsed.tablePlans,
                            body = body,
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun MarkdownBlock(
    content: String,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    onClickCitation: (String) -> Unit = {},
    isStreaming: Boolean = false,
    owner: Any? = null,
) {
    val body = LocalReadingBody.current?.takeIf { it.source == content }
    if (remember(content) { hasLongProseLine(content) }) {
        PlainBody(content, modifier, style, body)
        return
    }
    val effectiveOwner = owner ?: remember { Any() }
    val exporting = LocalExportContext.current
    val readingPosition = LocalChatReadingPosition.current
    val enteredDuringDrag = remember(effectiveOwner, content) {
        readingPosition?.navigatorDragging == true
    }
    val syncPlan = remember(content, isStreaming, exporting, effectiveOwner) {
        val cached = SettledMarkdownAstCache.get(content)
        val parsed = cached ?: if (exporting || (!isStreaming && !enteredDuringDrag && content.length <= SYNC_SETTLED_PARSE_LIMIT)) {
            runCatching { parseMarkdown(content) }.getOrNull()?.also { result ->
                if (!isStreaming) {
                    SettledMarkdownAstCache.put(content, result)
                }
            }
        } else {
            null
        }
        parsed?.let { renderPlanFromParseResult(effectiveOwner, 0L, content, it, parsedCharsThisStep = 0) }
    }

    var asyncPlan by remember(effectiveOwner) { mutableStateOf<StreamRenderPlan?>(null) }
    val updatedContent by rememberUpdatedState(content)
    val updatedStreaming by rememberUpdatedState(isStreaming)
    val updatedSyncPlan by rememberUpdatedState(syncPlan)

    if (!exporting) {
        LaunchedEffect(effectiveOwner) {
            val streamDoc = StreamDocument()
            var seq = 0L
            snapshotFlow { updatedContent to updatedStreaming }
                .distinctUntilChanged()
                .conflate()
                .collect { (text, streaming) ->
                    val cached = SettledMarkdownAstCache.get(text)
                    if (cached != null) {
                        if (streaming || asyncPlan != null || updatedSyncPlan?.source != text) {
                            asyncPlan = renderPlanFromParseResult(effectiveOwner, ++seq, text, cached, parsedCharsThisStep = 0)
                        }
                        return@collect
                    }
                    if (readingPosition?.navigatorDragging == true) {
                        delay(16L)
                    }
                    if (!streaming && text.length <= SYNC_SETTLED_PARSE_LIMIT) {
                        val parsed = if (readingPosition?.navigatorDragging == true || enteredDuringDrag) {
                            withContext(Dispatchers.Default) {
                                runCatching { parseMarkdown(text) }.getOrNull()
                            }
                        } else {
                            runCatching { parseMarkdown(text) }.getOrNull()
                        }
                        if (parsed != null) {
                            SettledMarkdownAstCache.put(text, parsed)
                            asyncPlan = renderPlanFromParseResult(effectiveOwner, ++seq, text, parsed, parsedCharsThisStep = 0)
                        } else if (updatedContent == text) {
                            asyncPlan = null
                        }
                        return@collect
                    }
                    val frame = StreamFrame(
                        owner = effectiveOwner,
                        seq = ++seq,
                        source = text,
                        streaming = streaming,
                    )
                    val plan = withContext(Dispatchers.Default) {
                        runCatching { streamDoc.advance(frame) }
                            .onFailure {
                                if (it is CancellationException) throw it
                                it.printStackTrace()
                            }
                            .getOrNull()
                    }
                    if (plan != null) {
                        asyncPlan = plan
                    } else if (updatedContent == text) {
                        asyncPlan = null
                    }
                    if (streaming) {
                        delay(STREAM_MARKDOWN_THROTTLE_MS)
                    }
                }
        }
    }

    val plan = resolveStreamPlan(content, isStreaming, syncPlan, asyncPlan)
    CompositionLocalProvider(LocalMarkdownOwner provides effectiveOwner) {
        when {
            plan == null -> {
                if (body != null) DisposableEffect(body) {
                    body.layout.parsing.add(body.part)
                    onDispose {
                        body.layout.parsing.remove(body.part)
                        body.layout.revision++
                    }
                }
                ProvideTextStyle(style) {
                    Text(
                        text = rememberLongLineText(content),
                        modifier = modifier.padding(horizontal = 4.dp),
                    )
                }
            }

            plan.hasHtml -> {
                MarkdownNew(
                    content = plan.source,
                    modifier = modifier,
                    style = style,
                    onClickCitation = onClickCitation,
                    parsed = plan.fullResult,
                )
            }

            else -> {
                ProvideTextStyle(style) {
                    Column(
                        modifier = modifier.padding(horizontal = 4.dp)
                    ) {
                        plan.blocks.fastForEach { block ->
                            key(plan.owner, block.normalizedStart + block.node.startOffset, block.node.type) {
                                when {
                                    block.plainText != null -> {
                                        PlainParagraph(
                                            text = block.plainText,
                                            hasNext = block.hasNext,
                                            body = body,
                                            start = block.normalizedStart + block.node.startOffset,
                                        )
                                    }

                                    block.node.type == MarkdownElementTypes.PARAGRAPH -> {
                                        Paragraph(
                                            node = block.node,
                                            content = block.localText,
                                            onClickCitation = onClickCitation,
                                            modifier = Modifier,
                                            body = body,
                                            baseOffset = block.normalizedStart,
                                            hasNextOverride = block.hasNext,
                                        )
                                    }

                                    else -> {
                                        MarkdownNode(
                                            node = block.node,
                                            content = block.localText,
                                            onClickCitation = onClickCitation,
                                            baseOffset = block.normalizedStart,
                                            hasNextOverride = block.hasNext,
                                            tablePlans = block.tablePlans,
                                            body = body,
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

// for debug
private fun dumpAst(node: ASTNode, text: String, indent: String = "") {
    println("$indent${node.type} ${if (node.children.isEmpty()) node.getTextInNode(text) else ""} | ${node.javaClass.simpleName}")
    node.children.fastForEach {
        dumpAst(it, text, "$indent  ")
    }
}

object HeaderStyle {
    private const val LINE_HEIGHT_RATIO = 1.25f

    fun fromLevel(level: Int, fontSizeRatio: Float): TextStyle {
        val fontSize = when (level) {
            1 -> 24.sp
            2 -> 22.sp
            3 -> 20.sp
            4 -> 18.sp
            5 -> 16.sp
            else -> 14.sp
        } * fontSizeRatio

        return TextStyle(
            fontStyle = FontStyle.Normal,
            fontWeight = FontWeight.Bold,
            fontSize = fontSize,
            lineHeight = fontSize * LINE_HEIGHT_RATIO,
        )
    }

    fun verticalPadding(level: Int) = when (level) {
        1 -> 16.dp
        2 -> 14.dp
        3 -> 12.dp
        4 -> 10.dp
        5 -> 8.dp
        else -> 6.dp
    }

    fun fromMarkdownType(type: IElementType, fontSizeRatio: Float): TextStyle = fromLevel(
        level = when (type) {
            MarkdownElementTypes.ATX_1 -> 1
            MarkdownElementTypes.ATX_2 -> 2
            MarkdownElementTypes.ATX_3 -> 3
            MarkdownElementTypes.ATX_4 -> 4
            MarkdownElementTypes.ATX_5 -> 5
            MarkdownElementTypes.ATX_6 -> 6
            else -> 6
        },
        fontSizeRatio = fontSizeRatio,
    )

    fun verticalPadding(type: IElementType) = verticalPadding(
        level = when (type) {
            MarkdownElementTypes.ATX_1 -> 1
            MarkdownElementTypes.ATX_2 -> 2
            MarkdownElementTypes.ATX_3 -> 3
            MarkdownElementTypes.ATX_4 -> 4
            MarkdownElementTypes.ATX_5 -> 5
            else -> 6
        }
    )
}

@Composable
private fun MarkdownNode(
    node: ASTNode,
    content: String,
    modifier: Modifier = Modifier,
    onClickCitation: (String) -> Unit = {},
    listLevel: Int = 0,
    baseOffset: Int = 0,
    hasNextOverride: Boolean? = null,
    tablePlans: Map<Int, TablePlan>? = null,
    body: ReadingBody? = null,
) {
    when (node.type) {
        // 文件根节点
        MarkdownElementTypes.MARKDOWN_FILE -> {
            val lastChild = node.children.lastOrNull()
            node.children.fastForEach { child ->
                MarkdownNode(
                    node = child,
                    content = content,
                    modifier = modifier,
                    onClickCitation = onClickCitation,
                    baseOffset = baseOffset,
                    hasNextOverride = child !== lastChild,
                    tablePlans = tablePlans,
                    body = body,
                )
            }
        }

        // 段落
        MarkdownElementTypes.PARAGRAPH -> {
            Paragraph(
                node = node,
                content = content,
                modifier = modifier,
                onClickCitation = onClickCitation,
                body = body,
                baseOffset = baseOffset,
                hasNextOverride = hasNextOverride,
            )
        }

        // 标题
        MarkdownElementTypes.ATX_1, MarkdownElementTypes.ATX_2, MarkdownElementTypes.ATX_3, MarkdownElementTypes.ATX_4, MarkdownElementTypes.ATX_5, MarkdownElementTypes.ATX_6 -> {
            val style = HeaderStyle.fromMarkdownType(
                type = node.type,
                fontSizeRatio = LocalSettings.current.displaySetting.fontSizeRatio,
            )
            val headingPadding = HeaderStyle.verticalPadding(node.type)
            ProvideTextStyle(value = LocalTextStyle.current.merge(style)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    node.children.fastForEach { child ->
                        if (child.type == MarkdownTokenTypes.ATX_CONTENT) {
                            Paragraph(
                                node = child,
                                content = content,
                                onClickCitation = onClickCitation,
                                modifier = modifier.padding(vertical = headingPadding),
                                trim = true,
                                baseOffset = baseOffset,
                            )
                        }
                    }
                }
            }
        }

        // 列表
        MarkdownElementTypes.UNORDERED_LIST -> {
            UnorderedListNode(
                node = node,
                content = content,
                modifier = modifier,
                onClickCitation = onClickCitation,
                level = listLevel,
                baseOffset = baseOffset,
                tablePlans = tablePlans,
            )
        }

        MarkdownElementTypes.ORDERED_LIST -> {
            OrderedListNode(
                node = node,
                content = content,
                modifier = modifier,
                onClickCitation = onClickCitation,
                level = listLevel,
                baseOffset = baseOffset,
                tablePlans = tablePlans,
            )
        }

        // Checkbox
        GFMTokenTypes.CHECK_BOX -> {
            val isChecked = node.getTextInNode(content).trim() == "[x]"
            Surface(
                shape = RoundedCornerShape(2.dp),
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.1f),
                modifier = modifier,
            ) {
                Box(
                    modifier = Modifier
                        .padding(2.dp)
                        .size(LocalTextStyle.current.fontSize.toDp() * 0.8f),
                    contentAlignment = Alignment.Center,
                ) {
                    if (isChecked) {
                        Icon(
                            imageVector = HugeIcons.Tick01,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }

        // 引用块
        MarkdownElementTypes.BLOCK_QUOTE -> {
            ProvideTextStyle(LocalTextStyle.current.copy(fontStyle = FontStyle.Italic)) {
                val borderColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f)
                val bgColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.2f)
                Column(
                    modifier = Modifier
                        .drawWithContent {
                            drawContent()
                            drawRect(
                                color = bgColor, size = size
                            )
                            drawRect(
                                color = borderColor, size = Size(10f, size.height)
                            )
                        }
                        .padding(8.dp)) {
                    node.children.fastForEach { child ->
                        MarkdownNode(
                            node = child,
                            content = content,
                            onClickCitation = onClickCitation,
                            baseOffset = baseOffset,
                            tablePlans = tablePlans,
                        )
                    }
                }
            }
        }

        // 链接
        MarkdownElementTypes.INLINE_LINK -> {
            val linkDest = node.findChildOfTypeRecursive(MarkdownElementTypes.LINK_DESTINATION)
                ?.getTextInNode(content)
                ?.trim()
                ?.removeSurrounding("<", ">")
                ?.trim()
                .orEmpty()
            val linkText = node.findChildOfTypeRecursive(MarkdownElementTypes.LINK_TEXT)
                ?.getTextInNode(content)
                ?.trim { it == '[' || it == ']' }
                ?.takeIf { it.isNotEmpty() }
                ?: linkDest
            val uriHandler = LocalUriHandler.current
            Text(
                text = linkText,
                color = MaterialTheme.colorScheme.primary,
                textDecoration = TextDecoration.Underline,
                modifier = modifier.clickable {
                    if (linkDest.isNotEmpty()) {
                        uriHandler.openUri(linkDest)
                    }
                })
        }

        // 加粗和斜体
        MarkdownElementTypes.EMPH -> {
            ProvideTextStyle(TextStyle(fontStyle = FontStyle.Italic)) {
                node.children.fastForEach { child ->
                    MarkdownNode(
                        node = child,
                        content = content,
                        modifier = modifier,
                        onClickCitation = onClickCitation,
                        baseOffset = baseOffset,
                        tablePlans = tablePlans,
                    )
                }
            }
        }

        MarkdownElementTypes.STRONG -> {
            ProvideTextStyle(TextStyle(fontWeight = FontWeight.Bold)) {
                node.children.fastForEach { child ->
                    MarkdownNode(
                        node = child,
                        content = content,
                        modifier = modifier,
                        onClickCitation = onClickCitation,
                        baseOffset = baseOffset,
                        tablePlans = tablePlans,
                    )
                }
            }
        }

        // GFM 特殊元素
        GFMElementTypes.STRIKETHROUGH -> {
            Text(
                text = node.getTextInNode(content), textDecoration = TextDecoration.LineThrough, modifier = modifier
            )
        }

        GFMElementTypes.TABLE -> {
            TableNode(
                node = node,
                content = content,
                modifier = modifier,
                baseOffset = baseOffset,
                plan = tablePlans?.get(node.startOffset),
                onClickCitation = onClickCitation,
            )
        }

        MarkdownTokenTypes.HORIZONTAL_RULE -> {
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 16.dp),
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.5f),
                thickness = 0.5.dp
            )
        }

        // 图片
        MarkdownElementTypes.IMAGE -> {
            val altText = node.findChildOfTypeRecursive(MarkdownElementTypes.LINK_TEXT)?.getTextInNode(content) ?: ""
            val imageUrl =
                node.findChildOfTypeRecursive(MarkdownElementTypes.LINK_DESTINATION)?.getTextInNode(content) ?: ""
            Column(
                modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally
            ) {
                WorkspaceMarkdownImage(
                    url = imageUrl,
                    contentDescription = altText,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .widthIn(min = 120.dp)
                        .heightIn(min = 120.dp),
                )
            }
        }

        GFMElementTypes.INLINE_MATH -> {
            val formula = node.getTextInNode(content)
            val enableLatexRendering = LocalSettings.current.displaySetting.enableLatexRendering
            if (enableLatexRendering) {
                MathInline(
                    formula, modifier = modifier.padding(horizontal = 1.dp),
                    fontSize = LocalTextStyle.current.fontSize
                )
            } else {
                Text(
                    text = formula,
                    fontFamily = FontFamily.Monospace,
                    modifier = modifier.padding(horizontal = 1.dp)
                )
            }
        }

        GFMElementTypes.BLOCK_MATH -> {
            val formula = node.getTextInNode(content)
            val enableLatexRendering = LocalSettings.current.displaySetting.enableLatexRendering
            if (enableLatexRendering) {
                MathBlock(
                    formula, modifier = modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    fontSize = LocalTextStyle.current.fontSize
                )
            } else {
                Text(
                    text = formula,
                    fontFamily = FontFamily.Monospace,
                    modifier = modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp)
                )
            }
        }

        MarkdownElementTypes.CODE_SPAN -> {
            val code = node.getTextInNode(content).trim('`')
            Text(
                text = code,
                fontFamily = JetbrainsMono,
                style = LocalTextStyle.current.copy(fontFeatureSettings = "'calt' 0, 'liga' 0, 'clig' 0"),
                modifier = modifier
            )
        }

        MarkdownElementTypes.CODE_BLOCK -> {
            val code = node.getTextInNode(content)
            Text(
                text = code,
                modifier = modifier,
            )
        }

        // 代码块
        MarkdownElementTypes.CODE_FENCE -> {
            val contentStartIndex = node.children.indexOfFirst { it.type == MarkdownTokenTypes.CODE_FENCE_CONTENT }
            if (contentStartIndex == -1) return
            val eolElement =
                node.children.subList(0, contentStartIndex).findLast { it.type == MarkdownTokenTypes.EOL } ?: return
            val codeContentStartOffset = eolElement.endOffset
            val codeContentEndOffset =
                node.children.findLast { it.type == MarkdownTokenTypes.CODE_FENCE_CONTENT }?.endOffset ?: return
            val code = content.substring(
                codeContentStartOffset, codeContentEndOffset
            ).trimIndent()

            val language =
                node.findChildOfTypeRecursive(MarkdownTokenTypes.FENCE_LANG)?.getTextInNode(content) ?: "plaintext"
            val hasEnd = node.findChildOfTypeRecursive(MarkdownTokenTypes.CODE_FENCE_END) != null

            TextPath(baseOffset + node.startOffset) {
                OriginalBlockTheme {
                    HighlightCodeBlock(
                        code = code,
                        language = language,
                        modifier = Modifier
                            .padding(bottom = 4.dp)
                            .fillMaxWidth(),
                        completeCodeBlock = hasEnd
                    )
                }
            }
        }

        MarkdownTokenTypes.TEXT -> {
            val text = node.getTextInNode(content)
            val block = rememberTextBlock(remember(text) { AnnotatedString(text) }, baseOffset + node.startOffset)
            Text(
                text = block.text,
                modifier = modifier.then(block.modifier),
                onTextLayout = block.onTextLayout,
            )
        }

        MarkdownElementTypes.HTML_BLOCK -> {
            val text = node.getTextInNode(content)
            OriginalBlockTheme {
                SimpleHtmlBlock(
                    html = text, modifier = modifier
                )
            }
        }

        // 其他类型的节点，递归处理子节点
        else -> {
            node.children.fastForEach { child ->
                MarkdownNode(
                    node = child,
                    content = content,
                    modifier = modifier,
                    onClickCitation = onClickCitation,
                    baseOffset = baseOffset,
                    tablePlans = tablePlans,
                )
            }
        }
    }
}

@Composable
private fun UnorderedListNode(
    node: ASTNode,
    content: String,
    modifier: Modifier = Modifier,
    onClickCitation: (String) -> Unit = {},
    level: Int = 0,
    baseOffset: Int = 0,
    tablePlans: Map<Int, TablePlan>? = null,
) {
    val bulletStyle = when (level % 3) {
        0 -> "• "
        1 -> "◦ "
        else -> "▪ "
    }

    Column(
        modifier = modifier.padding(start = (level * 8).dp)
    ) {
        node.children.fastForEach { child ->
            if (child.type == MarkdownElementTypes.LIST_ITEM) {
                ListItemNode(
                    node = child,
                    content = content,
                    bulletText = bulletStyle,
                    onClickCitation = onClickCitation,
                    level = level,
                    baseOffset = baseOffset,
                    tablePlans = tablePlans,
                )
            }
        }
    }
}

@Composable
private fun OrderedListNode(
    node: ASTNode,
    content: String,
    modifier: Modifier = Modifier,
    onClickCitation: (String) -> Unit = {},
    level: Int = 0,
    baseOffset: Int = 0,
    tablePlans: Map<Int, TablePlan>? = null,
) {
    Column(modifier.padding(start = (level * 8).dp)) {
        var index = 1
        node.children.fastForEach { child ->
            if (child.type == MarkdownElementTypes.LIST_ITEM) {
                val numberText =
                    child.findChildOfTypeRecursive(MarkdownTokenTypes.LIST_NUMBER)?.getTextInNode(content) ?: "$index. "
                ListItemNode(
                    node = child,
                    content = content,
                    bulletText = numberText,
                    onClickCitation = onClickCitation,
                    level = level,
                    baseOffset = baseOffset,
                    tablePlans = tablePlans,
                )
                index++
            }
        }
    }
}

@Composable
private fun ListItemNode(
    node: ASTNode,
    content: String,
    bulletText: String,
    onClickCitation: (String) -> Unit = {},
    level: Int,
    baseOffset: Int = 0,
    tablePlans: Map<Int, TablePlan>? = null,
) {
    Column {
        val (directContent, nestedLists) = separateContentAndLists(node)
        if (directContent.isNotEmpty()) {
            Row {
                Text(
                    text = bulletText,
                    modifier = Modifier.alignByBaseline(),
                    color = MaterialTheme.colorScheme.primary,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    directContent.fastForEach { contentChild ->
                        MarkdownNode(
                            node = contentChild,
                            content = content,
                            onClickCitation = onClickCitation,
                            listLevel = level,
                            baseOffset = baseOffset,
                            tablePlans = tablePlans,
                        )
                    }
                }
            }
        }
        nestedLists.fastForEach { nestedList ->
            MarkdownNode(
                node = nestedList,
                content = content,
                onClickCitation = onClickCitation,
                listLevel = level + 1,
                baseOffset = baseOffset,
                tablePlans = tablePlans,
            )
        }
    }
}

// 分离列表项的直接内容和嵌套列表
private fun separateContentAndLists(listItemNode: ASTNode): Pair<List<ASTNode>, List<ASTNode>> {
    val directContent = mutableListOf<ASTNode>()
    val nestedLists = mutableListOf<ASTNode>()
    listItemNode.children.fastForEach { child ->
        when (child.type) {
            MarkdownElementTypes.UNORDERED_LIST, MarkdownElementTypes.ORDERED_LIST -> {
                nestedLists.add(child)
            }

            else -> {
                directContent.add(child)
            }
        }
    }
    return directContent to nestedLists
}

private class ParagraphRendered(
    val text: AnnotatedString,
    val inlineContents: Map<String, InlineTextContent>,
    val hasInlineMath: Boolean,
)

private fun String.replaceBreakTags() = if ('<' in this) replace(BREAK_LINE_REGEX, "\n") else this

@Composable
private fun PlainParagraph(text: String, hasNext: Boolean, body: ReadingBody?, start: Int) {
    val quoteStyle = rememberQuotedTextStyle()
    val findStyle = rememberFindHighlightStyle()
    val rendered = remember(text, quoteStyle, findStyle) {
        ParagraphRendered(
            text = AnnotatedString(text.replaceBreakTags()).withQuotedTextHighlight(quoteStyle).withFindHighlight(findStyle),
            inlineContents = emptyMap(),
            hasInlineMath = false,
        )
    }
    ParagraphText(rendered, hasNext, Modifier, rememberParagraphLayout(body, start), start)
}

@Composable
private fun Paragraph(
    node: ASTNode,
    content: String,
    trim: Boolean = false,
    onClickCitation: (String) -> Unit = {},
    modifier: Modifier,
    body: ReadingBody? = null,
    baseOffset: Int = 0,
    hasNextOverride: Boolean? = null,
) {
    // dumpAst(node, content)
    if (node.findChildOfTypeRecursive(MarkdownElementTypes.IMAGE, GFMElementTypes.BLOCK_MATH) != null) {
        FlowRow(modifier = modifier) {
            node.children.fastForEach { child ->
                MarkdownNode(
                    node = child,
                    content = content,
                    onClickCitation = onClickCitation,
                    baseOffset = baseOffset,
                )
            }
        }
        return
    }

    val paragraphText = node.getTextInNode(content)
    val latestOnClickCitation by rememberUpdatedState(onClickCitation)
    val colorScheme = MaterialTheme.colorScheme
    val enableLatexRendering = LocalSettings.current.displaySetting.enableLatexRendering
    val quoteStyle = rememberQuotedTextStyle()
    val findStyle = rememberFindHighlightStyle()

    val textStyle = LocalTextStyle.current
    val density = LocalDensity.current
    val latexColorArgb = LocalContentColor.current.toArgb()
    val rendered = remember(
        paragraphText,
        node.type,
        trim,
        enableLatexRendering,
        latexColorArgb,
        colorScheme,
        textStyle,
        density,
        quoteStyle,
        findStyle,
    ) {
        val localInlines = HashMap<String, InlineTextContent>(0)
        val annotatedString = buildAnnotatedString {
            node.children.fastForEach { child ->
                appendMarkdownNodeContent(
                    node = child,
                    content = content,
                    inlineContents = localInlines,
                    colorScheme = colorScheme,
                    onClickCitation = { latestOnClickCitation(it) },
                    style = textStyle,
                    density = density,
                    trim = trim,
                    enableLatexRendering = enableLatexRendering,
                    latexColorArgb = latexColorArgb,
                )
            }
        }.withQuotedTextHighlight(quoteStyle).withFindHighlight(findStyle)
        ParagraphRendered(
            text = annotatedString,
            inlineContents = if (localInlines.isEmpty()) emptyMap() else localInlines,
            hasInlineMath = enableLatexRendering && node.findChildOfTypeRecursive(GFMElementTypes.INLINE_MATH) != null,
        )
    }
    val hasNext = hasNextOverride ?: (node.parent?.let { it.children.lastOrNull() !== node } == true)
    val absoluteStart = baseOffset + node.startOffset
    ParagraphText(rendered, hasNext, modifier, rememberParagraphLayout(body, absoluteStart), absoluteStart)
}

private fun Modifier.trackPosition(paragraph: MessageTextLayout.Paragraph?): Modifier =
    if (paragraph == null) this else onPlaced { paragraph.coordinates = it }

@Composable
private fun ParagraphText(
    rendered: ParagraphRendered,
    hasNext: Boolean,
    modifier: Modifier,
    paragraph: MessageTextLayout.Paragraph?,
    start: Int,
) {
    val block = rememberTextBlock(rendered.text, start)
    val bottomPadding = if (hasNext) {
        Modifier.padding(bottom = LocalTextStyle.current.fontSize.toDp() * LocalParagraphSpacingRatio.current)
    } else {
        Modifier
    }
    val onTextLayout = rememberCombinedTextLayout(paragraph, block.onTextLayoutCallback)
    Text(
        text = block.text,
        modifier = modifier.then(bottomPadding).trackPosition(paragraph).then(block.modifier),
        onTextLayout = onTextLayout,
        inlineContent = rendered.inlineContents,
        softWrap = true,
        overflow = TextOverflow.Visible,
        style = LocalTextStyle.current.copy(
            lineHeight = if (rendered.hasInlineMath) TextUnit.Unspecified else LocalTextStyle.current.lineHeight
        )
    )
}

// ---- U2: Precomputed TablePlan / CellPlan / TableCellText ----

internal sealed interface CellPlan {
    val raw: String
    val needsWidthHint: Boolean

    data object Empty : CellPlan {
        override val raw: String get() = ""
        override val needsWidthHint: Boolean get() = false
    }

    data class PlainText(
        override val raw: String,
        val localStart: Int = 0,
    ) : CellPlan {
        override val needsWidthHint: Boolean get() = false
    }

    data class InlineAst(
        override val raw: String,
        val content: String,
        val inlineNodes: List<ASTNode>,
        val hasInlineMath: Boolean,
        val localStart: Int = 0,
    ) : CellPlan {
        override val needsWidthHint: Boolean get() = false
    }

    data class Parsed(
        override val raw: String,
        val parsed: MarkdownParseResult,
        override val needsWidthHint: Boolean,
    ) : CellPlan

    data class LongPlain(
        override val raw: String,
    ) : CellPlan {
        override val needsWidthHint: Boolean get() = false
    }
}

internal data class TablePlan(
    val startOffset: Int,
    val originalMarkdown: String,
    val columnCount: Int,
    val headers: List<String>,
    val rows: List<List<String>>,
    val headerCells: List<CellPlan>,
    val bodyCells: List<List<CellPlan>>,
)

private val CELL_ORDERED_LIST_REGEX = Regex("^\\d{1,9}[.)](?:[ \\t]|$)")
private val CELL_THEMATIC_BREAK_REGEX = Regex("^(?:-[ \\t]*){3,}$|^(?:\\*[ \\t]*){3,}$|^(?:_[ \\t]*){3,}$")

internal fun startsWithBlockLevelSyntax(raw: String): Boolean {
    if (raw.isEmpty()) return false
    val first = raw[0]
    return when (first) {
        '#', '>', '|' -> true
        '`' -> raw.startsWith("```")
        '~' -> raw.startsWith("~~~")
        '-', '*', '+' -> raw.length == 1 || raw[1] == ' ' || raw[1] == '\t' || CELL_THEMATIC_BREAK_REGEX.matches(raw)
        '_' -> CELL_THEMATIC_BREAK_REGEX.matches(raw)
        in '0'..'9' -> CELL_ORDERED_LIST_REGEX.containsMatchIn(raw)
        else -> false
    }
}

private fun trimCellWhitespaceTokens(children: List<ASTNode>): List<ASTNode> {
    var start = 0
    var end = children.size
    while (start < end && (children[start].type == MarkdownTokenTypes.WHITE_SPACE || children[start].type == MarkdownTokenTypes.EOL)) {
        start++
    }
    while (end > start && (children[end - 1].type == MarkdownTokenTypes.WHITE_SPACE || children[end - 1].type == MarkdownTokenTypes.EOL)) {
        end--
    }
    return if (start < end) children.subList(start, end) else emptyList()
}

private fun buildCellPlan(
    cellNode: ASTNode?,
    content: String,
    cellCache: MutableMap<String, CellPlan>,
): CellPlan {
    if (cellNode == null) return CellPlan.Empty
    val raw = cellNode.getTextInNode(content).trim()
    if (raw.isEmpty()) return CellPlan.Empty
    cellCache[raw]?.let { return it }

    if (hasLongProseLine(raw)) {
        return CellPlan.LongPlain(raw).also { cellCache[raw] = it }
    }

    val hasComplexSyntax = "\$\$" in raw ||
        "\\(" in raw ||
        "\\[" in raw ||
        "![" in raw ||
        '\n' in raw ||
        '\r' in raw ||
        startsWithBlockLevelSyntax(raw) ||
        cellNode.findChildOfTypeRecursive(
            MarkdownElementTypes.IMAGE,
            GFMElementTypes.BLOCK_MATH,
            MarkdownElementTypes.HTML_BLOCK,
            MarkdownTokenTypes.HTML_TAG,
            MarkdownElementTypes.CODE_FENCE,
            MarkdownElementTypes.CODE_BLOCK,
            MarkdownElementTypes.UNORDERED_LIST,
            MarkdownElementTypes.ORDERED_LIST,
            MarkdownElementTypes.BLOCK_QUOTE,
            GFMElementTypes.TABLE,
        ) != null

    if (!hasComplexSyntax) {
        val trimmed = trimCellWhitespaceTokens(cellNode.children)
        if (trimmed.isNotEmpty() &&
            content.substring(trimmed.first().startOffset, trimmed.last().endOffset) == raw
        ) {
            val single = trimmed.singleOrNull()
            val plan = if (single is LeafASTNode && single.type == MarkdownTokenTypes.TEXT) {
                CellPlan.PlainText(raw = raw, localStart = 0)
            } else {
                val hasInlineMath = trimmed.any { it.findChildOfTypeRecursive(GFMElementTypes.INLINE_MATH) != null }
                CellPlan.InlineAst(
                    raw = raw,
                    content = content,
                    inlineNodes = trimmed,
                    hasInlineMath = hasInlineMath,
                    localStart = 0,
                )
            }
            cellCache[raw] = plan
            return plan
        }
    }

    // Fallback: parse standalone cell in the same background batch (never launch MarkdownBlock inside cells).
    val parsed = parseMarkdown(raw)
    val needsWidthHint = parsed.hasHtml ||
        parsed.astTree.findChildOfTypeRecursive(
            GFMElementTypes.TABLE,
            MarkdownElementTypes.IMAGE,
            GFMElementTypes.BLOCK_MATH,
            MarkdownElementTypes.CODE_FENCE,
            MarkdownElementTypes.HTML_BLOCK,
        ) != null
    return CellPlan.Parsed(raw = raw, parsed = parsed, needsWidthHint = needsWidthHint).also {
        cellCache[raw] = it
    }
}

internal fun buildTablePlan(
    tableNode: ASTNode,
    content: String,
    baseOffset: Int = 0,
    cellCache: MutableMap<String, CellPlan> = HashMap(),
): TablePlan? {
    val headerNode = tableNode.children.find { it.type == GFMElementTypes.HEADER }
    val headerAstCells = headerNode?.children?.filter { it.type == GFMTokenTypes.CELL }.orEmpty()
    val columnCount = headerAstCells.size
    if (columnCount == 0) return null

    val rowNodes = tableNode.children.filter { it.type == GFMElementTypes.ROW }
    val headers = headerAstCells.map { it.getTextInNode(content).trim() }
    val rows = rowNodes.map { rowNode ->
        rowNode.children.filter { it.type == GFMTokenTypes.CELL }.map { it.getTextInNode(content).trim() }
    }

    val headerCells = List(columnCount) { col ->
        buildCellPlan(headerAstCells.getOrNull(col), content, cellCache)
    }
    val bodyCells = rowNodes.map { rowNode ->
        val astCells = rowNode.children.filter { it.type == GFMTokenTypes.CELL }
        List(columnCount) { col ->
            buildCellPlan(astCells.getOrNull(col), content, cellCache)
        }
    }

    return TablePlan(
        startOffset = baseOffset + tableNode.startOffset,
        originalMarkdown = tableNode.getTextInNode(content).trim(),
        columnCount = columnCount,
        headers = headers,
        rows = rows,
        headerCells = headerCells,
        bodyCells = bodyCells,
    )
}

internal fun buildTablePlans(
    astTree: ASTNode,
    content: String,
    baseOffset: Int = 0,
): Map<Int, TablePlan> {
    val plans = HashMap<Int, TablePlan>(0)
    val cellCache = HashMap<String, CellPlan>()
    fun walk(node: ASTNode) {
        if (node.type == GFMElementTypes.TABLE) {
            buildTablePlan(node, content, baseOffset, cellCache)?.let { plans[node.startOffset] = it }
            return
        }
        node.children.fastForEach { walk(it) }
    }
    walk(astTree)
    return if (plans.isEmpty()) emptyMap() else plans
}

@Composable
private fun TableCellText(
    cell: CellPlan,
    onClickCitation: (String) -> Unit,
) {
    when (cell) {
        CellPlan.Empty -> Unit

        is CellPlan.LongPlain -> {
            PlainBody(cell.raw, Modifier, LocalTextStyle.current, body = null)
        }

        is CellPlan.PlainText -> {
            val quoteStyle = rememberQuotedTextStyle()
            val findStyle = rememberFindHighlightStyle()
            val annotated = remember(cell.raw, quoteStyle, findStyle) {
                AnnotatedString(cell.raw.replaceBreakTags())
                    .withQuotedTextHighlight(quoteStyle)
                    .withFindHighlight(findStyle)
            }
            val block = rememberTextBlock(annotated, cell.localStart)
            Text(
                text = block.text,
                modifier = Modifier.padding(horizontal = 4.dp).then(block.modifier),
                onTextLayout = block.onTextLayout,
                softWrap = true,
                overflow = TextOverflow.Visible,
                style = LocalTextStyle.current,
            )
        }

        is CellPlan.InlineAst -> {
            val latestOnClickCitation by rememberUpdatedState(onClickCitation)
            val colorScheme = MaterialTheme.colorScheme
            val enableLatexRendering = LocalSettings.current.displaySetting.enableLatexRendering
            val quoteStyle = rememberQuotedTextStyle()
            val findStyle = rememberFindHighlightStyle()
            val textStyle = LocalTextStyle.current
            val density = LocalDensity.current
            val latexColorArgb = LocalContentColor.current.toArgb()
            val rendered = remember(
                cell.raw,
                enableLatexRendering,
                latexColorArgb,
                colorScheme,
                textStyle,
                density,
                quoteStyle,
                findStyle,
            ) {
                val localInlines = HashMap<String, InlineTextContent>(0)
                val annotatedString = buildAnnotatedString {
                    cell.inlineNodes.fastForEach { child ->
                        appendMarkdownNodeContent(
                            node = child,
                            content = cell.content,
                            inlineContents = localInlines,
                            colorScheme = colorScheme,
                            onClickCitation = { latestOnClickCitation(it) },
                            style = textStyle,
                            density = density,
                            trim = false,
                            enableLatexRendering = enableLatexRendering,
                            latexColorArgb = latexColorArgb,
                        )
                    }
                }.withQuotedTextHighlight(quoteStyle).withFindHighlight(findStyle)
                ParagraphRendered(
                    text = annotatedString,
                    inlineContents = if (localInlines.isEmpty()) emptyMap() else localInlines,
                    hasInlineMath = enableLatexRendering && cell.hasInlineMath,
                )
            }
            val block = rememberTextBlock(rendered.text, cell.localStart)
            Text(
                text = block.text,
                modifier = Modifier.padding(horizontal = 4.dp).then(block.modifier),
                onTextLayout = block.onTextLayout,
                inlineContent = rendered.inlineContents,
                softWrap = true,
                overflow = TextOverflow.Visible,
                style = textStyle.copy(
                    lineHeight = if (rendered.hasInlineMath) TextUnit.Unspecified else textStyle.lineHeight,
                ),
            )
        }

        is CellPlan.Parsed -> {
            ParsedMarkdownContent(
                parsed = cell.parsed,
                modifier = Modifier,
                style = LocalTextStyle.current,
                onClickCitation = onClickCitation,
                body = null,
            )
        }
    }
}

@Composable
private fun TableNode(
    node: ASTNode,
    content: String,
    modifier: Modifier = Modifier,
    baseOffset: Int = 0,
    plan: TablePlan? = null,
    onClickCitation: (String) -> Unit = {},
) {
    val resolvedPlan = plan ?: remember(node, content, baseOffset) {
        buildTablePlan(node, content, baseOffset)
    } ?: return
    val columnCount = resolvedPlan.columnCount
    if (columnCount == 0) return

    val headers = List(columnCount) { columnIndex ->
        @Composable {
            TextPath(resolvedPlan.startOffset, 0, columnIndex) {
                TableCellText(
                    cell = resolvedPlan.headerCells[columnIndex],
                    onClickCitation = onClickCitation,
                )
            }
        }
    }

    val rowComposables = resolvedPlan.bodyCells.mapIndexed { rowIndex, rowCells ->
        List(columnCount) { columnIndex ->
            @Composable {
                TextPath(resolvedPlan.startOffset, rowIndex + 1, columnIndex) {
                    TableCellText(
                        cell = rowCells[columnIndex],
                        onClickCitation = onClickCitation,
                    )
                }
            }
        }
    }

    val clipboardManager = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val tableExporter = LocalTableExport.current
    val tableMarkdown = resolvedPlan.originalMarkdown

    // 渲染表格卡片（工具栏 + 表格）
    Column(
        modifier = modifier
            .padding(vertical = 8.dp)
            .clip(MaterialTheme.shapes.large)
            .border(BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant), MaterialTheme.shapes.large)
            .background(if (LocalMessageShell.current == null) MaterialTheme.colorScheme.surfaceContainer else MaterialTheme.colorScheme.surface)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.markdown_table_label),
                fontSize = 12.sp,
                lineHeight = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.weight(1f))
            Row(
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val iconSize = 16.dp
                val iconTint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)

                Icon(
                    imageVector = HugeIcons.Copy01,
                    contentDescription = stringResource(R.string.copy),
                    tint = iconTint,
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .onClick {
                            scope.launch {
                                clipboardManager.setClipEntry(ClipEntry(ClipData.newPlainText("table", tableMarkdown)))
                            }
                        }
                        .padding(4.dp)
                        .size(iconSize)
                )

                if (tableExporter != null) {
                    Icon(
                        imageVector = HugeIcons.Download04,
                        contentDescription = stringResource(R.string.editor_font_download),
                        tint = iconTint,
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .onClick {
                                tableExporter.export(
                                    TableExportPayload(
                                        headers = resolvedPlan.headers,
                                        rows = resolvedPlan.rows,
                                        suggestedFileName = "table_${
                                            Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
                                        }.csv",
                                    )
                                )
                            }
                            .padding(4.dp)
                            .size(iconSize)
                    )
                }
            }
        }
        // AMOLED 强劲模式下工具栏和表格同为纯黑，用分隔线分开
        if (LocalAmoledStrong.current) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
        DataTable(
            headers = headers,
            rows = rowComposables,
            zebraStriping = LocalMessageShell.current != null,
            columnMinWidths = List(columnCount) { 80.dp },
            columnMaxWidths = List(columnCount) { 200.dp },
            outerBorder = null,
            shape = RectangleShape,
            cellWidthHint = { row, col ->
                val cell = if (row == -1) {
                    resolvedPlan.headerCells.getOrNull(col)
                } else {
                    resolvedPlan.bodyCells.getOrNull(row)?.getOrNull(col)
                }
                if (cell?.needsWidthHint == true) 200.dp else null
            },
        )
    }
}

// 构建CSV内容，对包含逗号/引号/换行的字段进行转义
internal fun buildTableCsv(headerCells: List<String>, rows: List<List<String>>): String {
    fun escape(field: String): String {
        return if (field.any { it == ',' || it == '"' || it == '\n' }) {
            "\"${field.replace("\"", "\"\"")}\""
        } else {
            field
        }
    }
    return buildString {
        appendLine(headerCells.joinToString(",") { escape(it) })
        rows.forEach { row ->
            appendLine(row.joinToString(",") { escape(it) })
        }
    }
}

private fun AnnotatedString.Builder.appendMarkdownNodeContent(
    node: ASTNode,
    content: String,
    trim: Boolean = false,
    inlineContents: MutableMap<String, InlineTextContent>,
    colorScheme: ColorScheme,
    density: Density,
    style: TextStyle,
    enableLatexRendering: Boolean = true,
    latexColorArgb: Int = 0,
    onClickCitation: (String) -> Unit = {},
) {
    when {
        node.type == MarkdownTokenTypes.BLOCK_QUOTE -> {}

        node.type == GFMTokenTypes.GFM_AUTOLINK -> {
            val link = node.getTextInNode(content)
            withLink(LinkAnnotation.Url(link)) {
                withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                    append(link)
                }
            }
        }

        node is LeafASTNode -> {
            val text = node.getTextInNode(content)
            append((if (trim) text.trim() else text).replaceBreakTags())
        }

        node.type == MarkdownElementTypes.EMPH -> {
            withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                node.children.trim(MarkdownTokenTypes.EMPH, 1).fastForEach {
                    appendMarkdownNodeContent(
                        node = it,
                        content = content,
                        inlineContents = inlineContents,
                        colorScheme = colorScheme,
                        density = density,
                        style = style,
                        enableLatexRendering = enableLatexRendering,
                        latexColorArgb = latexColorArgb,
                        onClickCitation = onClickCitation
                    )
                }
            }
        }

        node.type == MarkdownElementTypes.STRONG -> {
            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                node.children.trim(MarkdownTokenTypes.EMPH, 2).fastForEach {
                    appendMarkdownNodeContent(
                        node = it,
                        content = content,
                        inlineContents = inlineContents,
                        colorScheme = colorScheme,
                        density = density,
                        style = style,
                        enableLatexRendering = enableLatexRendering,
                        latexColorArgb = latexColorArgb,
                        onClickCitation = onClickCitation
                    )
                }
            }
        }

        node.type == GFMElementTypes.STRIKETHROUGH -> {
            withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
                node.children.trim(GFMTokenTypes.TILDE, 2).fastForEach {
                    appendMarkdownNodeContent(
                        node = it,
                        content = content,
                        inlineContents = inlineContents,
                        colorScheme = colorScheme,
                        density = density,
                        style = style,
                        enableLatexRendering = enableLatexRendering,
                        latexColorArgb = latexColorArgb,
                        onClickCitation = onClickCitation
                    )
                }
            }
        }

        node.type == MarkdownElementTypes.INLINE_LINK -> {
            val linkDest =
                node.findChildOfTypeRecursive(MarkdownElementTypes.LINK_DESTINATION)?.getTextInNode(content)
                    ?.trim()
                    ?.removeSurrounding("<", ">")
                    ?.trim() ?: ""
            val linkText = node.findChildOfTypeRecursive(MarkdownElementTypes.LINK_TEXT)?.getTextInNode(content)
                ?.trim { it == '[' || it == ']' } ?: linkDest
            if (linkText.startsWith("citation,")) {
                // 如果是引用，则特殊处理
                val domain = linkText.substringAfter("citation,")
                val id = linkDest
                if (id.length == 6) {
                    inlineContents.putIfAbsent(
                        "citation:$linkDest", InlineTextContent(
                            placeholder = Placeholder(
                                width = (domain.length * 7).sp,
                                height = 1.em,
                                placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter,
                            ), children = {
                                Box(
                                    modifier = Modifier
                                        .clickable {
                                            onClickCitation(id.trim())
                                        }
                                        .fillMaxSize()
                                        .clip(CircleShape)
                                        .background(colorScheme.tertiaryContainer),
                                    contentAlignment = Alignment.Center) {
                                    Text(
                                        text = domain,
                                        modifier = Modifier.wrapContentSize(),
                                        style = TextStyle(
                                            fontSize = 10.sp,
                                            lineHeight = 10.sp,
                                            fontFamily = JetbrainsMono,
                                            color = colorScheme.onTertiaryContainer,
                                            fontWeight = FontWeight.Medium
                                        ),
                                    )
                                }
                            })
                    )
                    appendInlineContent("citation:$linkDest")
                }
            } else {
                withLink(LinkAnnotation.Url(linkDest)) {
                    withStyle(
                        SpanStyle(
                            color = colorScheme.primary, textDecoration = TextDecoration.Underline
                        )
                    ) {
                        append(linkText)
                    }
                }
            }
        }

        node.type == MarkdownElementTypes.AUTOLINK -> {
            val links = node.children.trim(MarkdownTokenTypes.LT, 1).trim(MarkdownTokenTypes.GT, 1)
            links.fastForEach { link ->
                withLink(LinkAnnotation.Url(link.getTextInNode(content))) {
                    withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                        append(link.getTextInNode(content))
                    }
                }
            }
        }

        node.type == MarkdownElementTypes.CODE_SPAN -> {
            val code = node.getTextInNode(content).trim('`')
            withStyle(
                SpanStyle(
                    fontFamily = JetbrainsMono,
                    fontFeatureSettings = "'calt' 0, 'liga' 0, 'clig' 0",
                    fontSize = 0.9.em,
                    color = colorScheme.primary,
                )
            ) {
                withAnnotation(QUOTE_HIGHLIGHT_SKIP_TAG, "") {
                    append(' ')
                    append(code)
                    append(' ')
                }
            }
        }

        node.type == GFMElementTypes.INLINE_MATH -> {
            val formula = node.getTextInNode(content)
            if (enableLatexRendering) withSource(formula) {
                val fontSizePx = with(density) { style.fontSize.toPx() }
                // 将过长的行内公式按顶层运算符水平拆分为多段，每段最大宽度限制为字号的两倍，
                // 使其能在文本流中换行，避免单体公式超出可用宽度被挤出屏幕
                val drawables = splitLatex(
                    latex = formula,
                    maxWidthPx = fontSizePx * 2,
                    fontSize = fontSizePx,
                    color = latexColorArgb,
                )
                if (drawables.isEmpty()) {
                    // 拆分失败时回退为单体内联渲染，直接复用单次缓存构建避免二次构建 JLatexMathDrawable
                    val singleDrawable = getLatexDrawable(
                        latex = formula,
                        fontSize = fontSizePx,
                        color = latexColorArgb,
                        background = Color.Transparent.toArgb(),
                    )
                    if (singleDrawable != null) {
                        val key = "latex:single:${formula.hashCode()}"
                        appendInlineContent(key, "[Latex]")
                        val (width, height) = with(density) {
                            singleDrawable.bounds.width().toSp() to singleDrawable.bounds.height().toSp()
                        }
                        inlineContents.putIfAbsent(
                            key,
                            InlineTextContent(
                                placeholder = Placeholder(
                                    width = width,
                                    height = height,
                                    placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter,
                                ),
                                children = {
                                    LatexDrawable(drawable = singleDrawable)
                                },
                            ),
                        )
                    } else {
                        withStyle(
                            SpanStyle(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 0.95.em,
                            )
                        ) {
                            append(formula)
                        }
                    }
                } else {
                    drawables.forEachIndexed { index, drawable ->
                        // 段间插入零宽空格，提供换行点
                        if (index > 0) append('\u200B')
                        val key = "latex:${formula.hashCode()}:$index"
                        appendInlineContent(key, "[Latex]")
                        val (width, height) = with(density) {
                            drawable.bounds.width().toSp() to drawable.bounds.height().toSp()
                        }
                        inlineContents.putIfAbsent(
                            key, InlineTextContent(
                                placeholder = Placeholder(
                                    width = width,
                                    height = height,
                                    placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter
                                ), children = {
                                    LatexDrawable(drawable = drawable)
                                })
                        )
                    }
                }
            } else {
                // 禁用 LaTeX 渲染时，以等宽字体显示原始公式
                withStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 0.95.em,
                    )
                ) {
                    append(formula)
                }
            }
        }

        // 其他类型继续递归处理
        else -> {
            node.children.fastForEach {
                appendMarkdownNodeContent(
                    node = it,
                    content = content,
                    inlineContents = inlineContents,
                    colorScheme = colorScheme,
                    density = density,
                    style = style,
                    enableLatexRendering = enableLatexRendering,
                    latexColorArgb = latexColorArgb,
                    onClickCitation = onClickCitation
                )
            }
        }
    }
}

private fun ASTNode.getTextInNode(text: String): String {
    return text.substring(startOffset, endOffset)
}

private fun ASTNode.getTextInNode(text: String, type: IElementType): String {
    var startOffset = -1
    var endOffset = -1
    children.fastForEach {
        if (it.type == type) {
            if (startOffset == -1) {
                startOffset = it.startOffset
            }
            endOffset = it.endOffset
        }
    }
    if (startOffset == -1 || endOffset == -1) {
        return ""
    }
    return text.substring(startOffset, endOffset)
}

private fun ASTNode.findChildOfTypeRecursive(vararg types: IElementType): ASTNode? {
    if (this.type in types) return this
    for (child in children) {
        val result = child.findChildOfTypeRecursive(*types)
        if (result != null) return result
    }
    return null
}

private fun ASTNode.traverseChildren(
    action: (ASTNode) -> Unit
) {
    children.fastForEach { child ->
        action(child)
        child.traverseChildren(action)
    }
}

private fun List<ASTNode>.trim(type: IElementType, size: Int): List<ASTNode> {
    if (this.isEmpty() || size <= 0) return this
    var start = 0
    var end = this.size
    // 从头裁剪
    var trimmed = 0
    while (start < end && trimmed < size && this[start].type == type) {
        start++
        trimmed++
    }
    // 从尾裁剪
    trimmed = 0
    while (end > start && trimmed < size && this[end - 1].type == type) {
        end--
        trimmed++
    }
    return this.subList(start, end)
}

/** 开启「引号内文字高亮」时用主题色标出引号括起来的文字，关闭时为 null */
@Composable
internal fun rememberQuotedTextStyle(): SpanStyle? {
    val enabled = LocalSettings.current.displaySetting.enableQuoteHighlight
    val color = MaterialTheme.colorScheme.tertiary
    return remember(enabled, color) { if (enabled) SpanStyle(color = color) else null }
}
