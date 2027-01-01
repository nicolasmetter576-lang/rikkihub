package me.rerere.rikkihub.ui.components.richtext

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.HorizontalDivider
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.withAnnotation
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.TextUnitType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastForEach
import androidx.core.graphics.toColorInt
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkihub.ui.components.table.DataTable
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.theme.JetbrainsMono
import me.rerere.rikkihub.utils.toDp
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.html.HtmlGenerator
import org.intellij.markdown.parser.LinkMap
import org.intellij.markdown.parser.MarkdownParser
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode

// ---- Preprocessing (mirrors Markdown.kt logic) ----

private val NUMERIC_LINE_HEIGHT_REGEX = Regex("[0-9]*\\.?[0-9]+")

// 更大的 CSS 字号、行高会把文字布局撑过 Compose 的尺寸上限（16777215px）而崩溃
private const val MAX_CSS_TEXT_SIZE_SP = 256f
private val WHITESPACE_REGEX = Regex("\\s+")

private fun preProcess(rawContent: String): String =
    normalizeLatexDelimiters(normalizeMarkdownLineEndings(rawContent), collapseBlockLineBreaks = false)

// ---- HTML generation ----

private val flavour by lazy {
    GFMFlavourDescriptor(makeHttpsAutoLinks = true, useSafeLinks = true)
}

internal fun generateMarkdownHtml(content: String, parsed: MarkdownParseResult? = null): String {
    if (parsed != null) {
        // 复用调用方已完成的预处理与 AST，避免二次解析
        return htmlGenerator(parsed.preprocessed, parsed.astTree).generateHtml()
    }
    val preprocessed = preProcess(content)
    val tree = MarkdownParser(flavour).buildMarkdownTreeFromString(preprocessed)
    return htmlGenerator(preprocessed, tree).generateHtml()
}

private fun htmlGenerator(text: String, tree: ASTNode): HtmlGenerator {
    val providers = flavour.createHtmlGeneratingProviders(LinkMap.buildLinkMap(tree, text), null) + mapOf(
        GFMElementTypes.INLINE_MATH to HtmlMathProvider(inline = true),
        GFMElementTypes.BLOCK_MATH to HtmlMathProvider(inline = false),
    )
    return HtmlGenerator(text, tree, providers, false)
}

// ---- Background immutable HtmlRenderPlan (zero main-thread select() / outerHtml()) ----

internal sealed interface HtmlPlanNode {
    val path: List<Int>
}

internal data class HtmlPlanText(
    override val path: List<Int>,
    val text: String,
) : HtmlPlanNode

internal data class HtmlTableCellPlan(
    val element: HtmlPlanElement,
    val needsWidthHint: Boolean,
)

internal data class HtmlTablePlan(
    val columnCount: Int,
    val headers: List<HtmlTableCellPlan>,
    val rows: List<List<HtmlTableCellPlan>>,
)

internal data class HtmlPlanElement(
    override val path: List<Int>,
    val tag: String,
    val styleAttr: String,
    val attrs: Map<String, String>,
    val classes: Set<String>,
    val children: List<HtmlPlanNode>,
    val text: String,
    val hasNextElementSibling: Boolean,
    val hasImagesInSubtree: Boolean,
    val hasBlockMathInSubtree: Boolean,
    val hasInlineMathInSubtree: Boolean,
    val hasComplexTableCellContent: Boolean,
    val tablePlan: HtmlTablePlan? = null,
    val codeLanguage: String? = null,
    val codeBody: String? = null,
    val taskCheckboxChecked: Boolean? = null,
) : HtmlPlanNode {
    fun attr(name: String): String = attrs[name].orEmpty()
    fun hasAttr(name: String): Boolean = name in attrs
    fun hasClass(name: String): Boolean = name in classes
}

internal data class HtmlRenderPlan(
    val bodyChildren: List<HtmlPlanNode>,
)

private val PURE_INLINE_TABLE_TAGS = setOf(
    "b", "strong", "i", "em", "del", "s", "strike", "u", "code", "a", "font", "br", "span",
    "sup", "sub", "small", "mark", "abbr", "kbd", "var", "samp", "cite", "q",
)

private val HTML_TABLE_COMPLEX_WIDTH_HINT_DP = 200.dp

internal fun buildHtmlRenderPlan(document: Document): HtmlRenderPlan {
    val body = document.body()
    val bodyPath = generateSequence<Node>(body) { it.parent() }
        .map { it.siblingIndex() }
        .toList()
        .asReversed()
    val children = body.childNodes().mapNotNull { buildPlanNode(it, bodyPath) }
    return HtmlRenderPlan(children)
}

private fun buildPlanNode(node: Node, parentPath: List<Int>): HtmlPlanNode? {
    val path = parentPath + node.siblingIndex()
    return when (node) {
        is TextNode -> HtmlPlanText(path = path, text = node.text())
        is Element -> buildPlanElement(node, path)
        else -> null
    }
}

private fun buildPlanElement(element: Element, path: List<Int>): HtmlPlanElement {
    val tag = element.tagName().lowercase()
    val attrs = if (element.attributesSize() == 0) {
        emptyMap()
    } else {
        buildMap(element.attributesSize()) {
            for (attr in element.attributes()) {
                put(attr.key.lowercase(), attr.value)
            }
        }
    }
    val classes = element.classNames().let { if (it.isEmpty()) emptySet() else it.toSet() }
    val children = element.childNodes().mapNotNull { buildPlanNode(it, path) }

    val isMathSpan = tag == "span" && "math" in classes
    val isInlineMath = isMathSpan && attrs["inline"] == "true"
    val isBlockMath = isMathSpan && attrs["inline"] != "true"
    val isImg = tag == "img"

    var hasImages = isImg
    var hasBlockMath = isBlockMath
    var hasInlineMath = isInlineMath
    var hasComplex = isBlockMath || tag !in PURE_INLINE_TABLE_TAGS

    for (child in children) {
        if (child is HtmlPlanElement) {
            if (child.hasImagesInSubtree) hasImages = true
            if (child.hasBlockMathInSubtree) hasBlockMath = true
            if (child.hasInlineMathInSubtree) hasInlineMath = true
            if (child.hasComplexTableCellContent) hasComplex = true
        }
    }

    val tablePlan = if (tag == "table") buildHtmlTablePlan(children) else null
    val codeLanguage: String?
    val codeBody: String?
    if (tag == "pre") {
        val codeEl = findFirstElementByTag(element, "code")
        codeLanguage = codeEl?.classNames()
            ?.find { it.startsWith("language-") }
            ?.removePrefix("language-")
            ?: "plaintext"
        codeBody = (codeEl?.wholeText() ?: element.wholeText()).trimEnd('\n')
    } else {
        codeLanguage = null
        codeBody = null
    }

    val taskCheckboxChecked = if (tag == "li" && "task-list-item" in classes) {
        findCheckboxInput(children)?.hasAttr("checked")
    } else {
        null
    }

    val needsText = isMathSpan || tag == "code" || tag == "a" || tag == "summary" || tag == "details"
    return HtmlPlanElement(
        path = path,
        tag = tag,
        styleAttr = attrs["style"].orEmpty(),
        attrs = attrs,
        classes = classes,
        children = children,
        text = if (needsText) element.text() else "",
        hasNextElementSibling = element.nextElementSibling() != null,
        hasImagesInSubtree = hasImages,
        hasBlockMathInSubtree = hasBlockMath,
        hasInlineMathInSubtree = hasInlineMath,
        hasComplexTableCellContent = hasComplex,
        tablePlan = tablePlan,
        codeLanguage = codeLanguage,
        codeBody = codeBody,
        taskCheckboxChecked = taskCheckboxChecked,
    )
}

private fun findFirstElementByTag(root: Element, tag: String): Element? {
    for (child in root.children()) {
        if (child.tagName().equals(tag, ignoreCase = true)) return child
        findFirstElementByTag(child, tag)?.let { return it }
    }
    return null
}

private fun findCheckboxInput(nodes: List<HtmlPlanNode>): HtmlPlanElement? {
    for (node in nodes) {
        if (node is HtmlPlanElement) {
            if (node.tag == "input" && node.attr("type") == "checkbox") return node
            if (node.tag != "ul" && node.tag != "ol") {
                findCheckboxInput(node.children)?.let { return it }
            }
        }
    }
    return null
}

private fun buildHtmlTablePlan(tableChildren: List<HtmlPlanNode>): HtmlTablePlan {
    val headerCells = mutableListOf<HtmlTableCellPlan>()
    val bodyRows = mutableListOf<List<HtmlTableCellPlan>>()

    fun cellPlan(cell: HtmlPlanElement): HtmlTableCellPlan {
        // Any cell containing non-pure-inline / nested table / details / img / pre / block math
        // MUST use a non-null cellWidthHint so DataTable never queries maxIntrinsicWidth on SubcomposeLayout.
        val complex = cell.children.any { it is HtmlPlanElement && it.hasComplexTableCellContent }
        return HtmlTableCellPlan(element = cell, needsWidthHint = complex)
    }

    fun collectTrs(sectionChildren: List<HtmlPlanNode>, intoHeaders: Boolean) {
        for (child in sectionChildren) {
            if (child is HtmlPlanElement && child.tag == "tr") {
                if (intoHeaders) {
                    for (cell in child.children) {
                        if (cell is HtmlPlanElement && cell.tag == "th") {
                            headerCells.add(cellPlan(cell))
                        }
                    }
                } else {
                    val rowCells = child.children.mapNotNull { cell ->
                        if (cell is HtmlPlanElement && cell.tag == "td") cellPlan(cell) else null
                    }
                    bodyRows.add(rowCells)
                }
            }
        }
    }

    for (child in tableChildren) {
        if (child is HtmlPlanElement) {
            when (child.tag) {
                "thead" -> collectTrs(child.children, intoHeaders = true)
                "tbody" -> collectTrs(child.children, intoHeaders = false)
                "tr" -> {
                    val hasTh = child.children.any { it is HtmlPlanElement && it.tag == "th" }
                    if (hasTh && headerCells.isEmpty()) {
                        for (cell in child.children) {
                            if (cell is HtmlPlanElement && cell.tag == "th") {
                                headerCells.add(cellPlan(cell))
                            }
                        }
                    } else {
                        val rowCells = child.children.mapNotNull { cell ->
                            if (cell is HtmlPlanElement && cell.tag == "td") cellPlan(cell) else null
                        }
                        if (rowCells.isNotEmpty()) bodyRows.add(rowCells)
                    }
                }
            }
        }
    }

    val columnCount = headerCells.size.takeIf { it > 0 }
        ?: bodyRows.firstOrNull()?.size
        ?: 0
    return HtmlTablePlan(
        columnCount = columnCount,
        headers = headerCells,
        rows = bodyRows,
    )
}

// ---- Main composable ----

@Composable
internal fun MarkdownNew(
    content: String,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    onClickCitation: (String) -> Unit = {},
    parsed: MarkdownParseResult? = null,
) {
    val plan = parsed?.htmlPlan ?: remember(content, parsed) {
        val document = parsed?.htmlDocument ?: run {
            val html = generateMarkdownHtml(content, parsed)
            runCatching { Jsoup.parse(html) }.getOrElse { Jsoup.parse("") }
        }
        buildHtmlRenderPlan(document)
    }

    ProvideTextStyle(style) {
        Column(modifier = modifier.padding(start = 4.dp)) {
            plan.bodyChildren.fastForEach { node ->
                HtmlBodyNode(node = node, onClickCitation = onClickCitation)
            }
        }
    }
}

@Composable
private fun PlainNodeText(path: List<Int>, text: String) {
    val pathArray = remember(path) { path.toIntArray() }
    val block = rememberTextBlock(remember(text) { AnnotatedString(text) }, *pathArray)
    Text(text = block.text, modifier = block.modifier, onTextLayout = block.onTextLayout)
}

// ---- Node dispatching ----

@Composable
private fun HtmlStyledElement(
    element: HtmlPlanElement,
    content: @Composable () -> Unit,
) {
    val baseTextStyle = LocalTextStyle.current
    val density = LocalDensity.current
    val elementStyle = remember(element.styleAttr, density, baseTextStyle) {
        element.styleAttr.takeIf { it.isNotBlank() }?.let {
            parseBlockTextStyle(
                style = it,
                density = density,
                baseTextStyle = baseTextStyle,
            )
        }
    }

    if (elementStyle != null) {
        ProvideTextStyle(baseTextStyle.merge(elementStyle), content)
    } else {
        content()
    }
}

@Composable
private fun HtmlBodyNode(node: HtmlPlanNode, onClickCitation: (String) -> Unit) {
    when (node) {
        is HtmlPlanElement -> HtmlBlockElement(element = node, onClickCitation = onClickCitation)
        is HtmlPlanText -> {
            val text = node.text.trim()
            if (text.isNotEmpty()) PlainNodeText(node.path, text)
        }
    }
}

@Composable
private fun HtmlBlockElement(
    element: HtmlPlanElement,
    onClickCitation: (String) -> Unit,
    listLevel: Int = 0,
) {
    when (element.tag) {
        "p" -> HtmlParagraph(
            element = element,
            onClickCitation = onClickCitation,
            modifier = if (element.hasNextElementSibling)
                Modifier.padding(bottom = LocalTextStyle.current.fontSize.toDp() * LocalParagraphSpacingRatio.current)
            else Modifier,
        )

        "h1", "h2", "h3", "h4", "h5", "h6" -> HtmlHeading(
            element = element,
            onClickCitation = onClickCitation,
        )

        "ul" -> HtmlList(
            element = element,
            ordered = false,
            onClickCitation = onClickCitation,
            level = listLevel,
        )

        "ol" -> HtmlList(
            element = element,
            ordered = true,
            onClickCitation = onClickCitation,
            level = listLevel,
        )

        "pre" -> HtmlCodeBlock(element = element)

        "blockquote" -> HtmlStyledElement(element = element) {
            HtmlBlockquote(element = element, onClickCitation = onClickCitation)
        }

        "table" -> HtmlStyledElement(element = element) {
            HtmlTable(element = element, onClickCitation = onClickCitation)
        }

        "hr" -> HorizontalDivider(
            modifier = Modifier.padding(vertical = 16.dp),
            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.5f),
            thickness = 0.5.dp,
        )

        "img" -> {
            val src = element.attr("src")
            val alt = element.attr("alt")
            if (src.isNotEmpty()) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    WorkspaceMarkdownImage(
                        url = src,
                        contentDescription = alt.takeIf { it.isNotEmpty() },
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .widthIn(min = 120.dp)
                            .heightIn(min = 120.dp),
                    )
                }
            }
        }

        "span" -> {
            if (element.hasClass("math") && element.attr("inline") != "true") {
                HtmlMathBlock(formula = element.text)
            } else {
                HtmlInlineGroup(nodes = listOf(element), onClickCitation = onClickCitation)
            }
        }

        "details" -> HtmlStyledElement(element = element) {
            HtmlDetails(element = element, onClickCitation = onClickCitation)
        }

        "progress" -> HtmlProgress(element = element)

        "div" -> HtmlStyledElement(element = element) {
            Column(modifier = Modifier.fillMaxWidth()) {
                element.children.fastForEach { HtmlBodyNode(it, onClickCitation) }
            }
        }

        else -> HtmlStyledElement(element = element) {
            element.children.fastForEach { HtmlBodyNode(it, onClickCitation) }
        }
    }
}

// ---- Block renderers ----

@Composable
private fun HtmlParagraph(
    element: HtmlPlanElement,
    onClickCitation: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val baseTextStyle = LocalTextStyle.current
    val density = LocalDensity.current
    val paragraphStyle = remember(element.styleAttr, density, baseTextStyle) {
        element.styleAttr.takeIf { it.isNotBlank() }?.let {
            parseBlockTextStyle(
                style = it,
                density = density,
                baseTextStyle = baseTextStyle,
            )
        }
    }

    if (paragraphStyle != null) {
        ProvideTextStyle(baseTextStyle.merge(paragraphStyle)) {
            HtmlParagraphContent(element = element, onClickCitation = onClickCitation, density = density, modifier = modifier)
        }
    } else {
        HtmlParagraphContent(element = element, onClickCitation = onClickCitation, density = density, modifier = modifier)
    }
}

@Composable
private fun HtmlParagraphContent(
    element: HtmlPlanElement,
    onClickCitation: (String) -> Unit,
    density: Density,
    modifier: Modifier = Modifier,
) {
    if (element.hasImagesInSubtree || element.hasBlockMathInSubtree) {
        FlowRow(
            modifier = modifier.fillMaxWidth(),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            element.children.fastForEach { child ->
                HtmlInlineAsComposable(node = child, onClickCitation = onClickCitation)
            }
        }
        return
    }

    val enableLatexRendering = LocalSettings.current.displaySetting.enableLatexRendering
    val hasInlineMath = element.hasInlineMathInSubtree
    val colorScheme = MaterialTheme.colorScheme
    val textStyle = LocalTextStyle.current
    val latexColorArgb = LocalContentColor.current.toArgb()
    val quoteStyle = rememberQuotedTextStyle()
    val findStyle = rememberFindHighlightStyle()

    val (annotatedString, inlineContents) = remember(
        element,
        enableLatexRendering,
        latexColorArgb,
        colorScheme,
        density,
        textStyle,
        onClickCitation,
        quoteStyle,
        findStyle,
    ) {
        val contents = mutableMapOf<String, InlineTextContent>()
        val text = buildAnnotatedString {
            element.children.fastForEach { child ->
                appendHtmlInlineNode(
                    node = child,
                    colorScheme = colorScheme,
                    inlineContents = contents,
                    density = density,
                    style = textStyle,
                    enableLatexRendering = enableLatexRendering,
                    latexColorArgb = latexColorArgb,
                    onClickCitation = onClickCitation,
                )
            }
        }.withQuotedTextHighlight(quoteStyle).withFindHighlight(findStyle)
        text to contents
    }

    val pathArray = remember(element.path) { element.path.toIntArray() }
    val block = rememberTextBlock(annotatedString, *pathArray)
    Text(
        text = block.text,
        inlineContent = inlineContents,
        softWrap = true,
        overflow = TextOverflow.Visible,
        modifier = modifier.fillMaxWidth().then(block.modifier),
        onTextLayout = block.onTextLayout,
        style = textStyle.copy(
            lineHeight = if (hasInlineMath && enableLatexRendering)
                TextUnit.Unspecified
            else
                textStyle.lineHeight,
        ),
    )
}

@Composable
private fun HtmlHeading(element: HtmlPlanElement, onClickCitation: (String) -> Unit) {
    val level = element.tag.removePrefix("h").toIntOrNull() ?: 1
    val headingStyle = HeaderStyle.fromLevel(
        level = level,
        fontSizeRatio = LocalSettings.current.displaySetting.fontSizeRatio,
    )
    val verticalPadding = HeaderStyle.verticalPadding(level)
    ProvideTextStyle(LocalTextStyle.current.merge(headingStyle)) {
        Box(modifier = Modifier.padding(vertical = verticalPadding)) {
            HtmlParagraph(element = element, onClickCitation = onClickCitation)
        }
    }
}

@Composable
private fun HtmlList(
    element: HtmlPlanElement,
    ordered: Boolean,
    onClickCitation: (String) -> Unit,
    level: Int,
) {
    HtmlStyledElement(element = element) {
        Column(modifier = Modifier.padding(start = (level * 8).dp, top = 4.dp, bottom = 4.dp)) {
            val bulletBase = when (level % 3) {
                0 -> "•"; 1 -> "◦"; else -> "▪"
            }
            var orderedIndex = 1
            element.children.fastForEach { item ->
                if (item is HtmlPlanElement && item.tag == "li") {
                    val bullet = if (ordered) "${orderedIndex++}. " else "$bulletBase "
                    HtmlListItem(
                        item = item,
                        bulletText = bullet,
                        onClickCitation = onClickCitation,
                        level = level,
                    )
                }
            }
        }
    }
}

@Composable
private fun HtmlListItem(
    item: HtmlPlanElement,
    bulletText: String,
    onClickCitation: (String) -> Unit,
    level: Int,
) {
    val isTaskItem = item.taskCheckboxChecked != null
    val isChecked = item.taskCheckboxChecked == true

    HtmlStyledElement(element = item) {
        Column {
            Row(
                verticalAlignment = Alignment.Top,
                modifier = Modifier.padding(vertical = 2.dp),
            ) {
                if (isTaskItem) {
                    Surface(
                        shape = RoundedCornerShape(2.dp),
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.1f),
                        modifier = Modifier.padding(end = 4.dp, top = 2.dp),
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
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                } else {
                    Text(
                        text = bulletText,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.alignByBaseline(),
                    )
                }

                Column(modifier = Modifier.weight(1f)) {
                    val groups = remember(item) {
                        val directContentNodes = item.children.filter { node ->
                            !(node is HtmlPlanElement &&
                                (node.tag == "ul" || node.tag == "ol" ||
                                    (node.tag == "input" && node.attr("type") == "checkbox")))
                        }
                        val grouped = mutableListOf<MutableList<HtmlPlanNode>>()
                        directContentNodes.fastForEach { node ->
                            if (node is HtmlPlanElement && node.tag == "p") {
                                grouped.add(mutableListOf(node))
                            } else {
                                val last = grouped.lastOrNull()
                                if (last != null && last.none { it is HtmlPlanElement && it.tag == "p" }) {
                                    last.add(node)
                                } else {
                                    grouped.add(mutableListOf(node))
                                }
                            }
                        }
                        grouped
                    }
                    groups.fastForEach { group ->
                        val first = group.firstOrNull()
                        if (first is HtmlPlanElement && first.tag == "p") {
                            HtmlParagraph(element = first, onClickCitation = onClickCitation)
                        } else {
                            HtmlInlineGroup(nodes = group, onClickCitation = onClickCitation)
                        }
                    }
                }
            }

            item.children.fastForEach { child ->
                if (child is HtmlPlanElement && (child.tag == "ul" || child.tag == "ol")) {
                    HtmlList(
                        element = child,
                        ordered = child.tag == "ol",
                        onClickCitation = onClickCitation,
                        level = level + 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun HtmlCodeBlock(element: HtmlPlanElement) {
    val language = element.codeLanguage ?: "plaintext"
    val code = element.codeBody.orEmpty()
    val pathArray = remember(element.path) { element.path.toIntArray() }

    TextPath(*pathArray) {
        OriginalBlockTheme {
            HighlightCodeBlock(
                code = code,
                language = language,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 4.dp),
                completeCodeBlock = true,
            )
        }
    }
}

@Composable
private fun HtmlBlockquote(element: HtmlPlanElement, onClickCitation: (String) -> Unit) {
    ProvideTextStyle(LocalTextStyle.current.copy(fontStyle = FontStyle.Italic)) {
        val borderColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f)
        val bgColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.2f)
        Column(
            modifier = Modifier
                .drawWithContent {
                    drawContent()
                    drawRect(color = bgColor, size = size)
                    drawRect(color = borderColor, size = Size(10f, size.height))
                }
                .padding(8.dp),
        ) {
            element.children.fastForEach { HtmlBodyNode(it, onClickCitation) }
        }
    }
}

@Composable
private fun HtmlMathBlock(formula: String) {
    val enableLatexRendering = LocalSettings.current.displaySetting.enableLatexRendering
    if (enableLatexRendering) {
        MathBlock(
            latex = formula,
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp),
        )
    } else {
        Text(
            text = formula,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp),
        )
    }
}

@Composable
private fun HtmlTableCellContent(
    cell: HtmlTableCellPlan,
    onClickCitation: (String) -> Unit,
) {
    HtmlStyledElement(element = cell.element) {
        if (cell.needsWidthHint) {
            Column {
                cell.element.children.fastForEach { child ->
                    HtmlBodyNode(node = child, onClickCitation = onClickCitation)
                }
            }
        } else {
            HtmlInlineGroup(
                nodes = cell.element.children,
                onClickCitation = onClickCitation,
            )
        }
    }
}

@Composable
private fun HtmlTable(element: HtmlPlanElement, onClickCitation: (String) -> Unit) {
    val plan = element.tablePlan ?: return
    val columnCount = plan.columnCount
    if (columnCount == 0) return

    val headers: List<@Composable () -> Unit> = List(columnCount) { col ->
        @Composable {
            val cell = plan.headers.getOrNull(col)
            if (cell != null) {
                HtmlTableCellContent(cell = cell, onClickCitation = onClickCitation)
            }
        }
    }

    val rows: List<List<@Composable () -> Unit>> = plan.rows.map { rowCells ->
        List(columnCount) { col ->
            @Composable {
                val cell = rowCells.getOrNull(col)
                if (cell != null) {
                    HtmlTableCellContent(cell = cell, onClickCitation = onClickCitation)
                }
            }
        }
    }

    DataTable(
        headers = headers,
        rows = rows,
        zebraStriping = LocalMessageShell.current != null,
        modifier = Modifier.padding(vertical = 8.dp),
        columnMinWidths = List(columnCount) { 80.dp },
        columnMaxWidths = List(columnCount) { 200.dp },
        cellWidthHint = { row, col ->
            val cell = if (row == -1) plan.headers.getOrNull(col) else plan.rows.getOrNull(row)?.getOrNull(col)
            if (cell?.needsWidthHint == true) HTML_TABLE_COMPLEX_WIDTH_HINT_DP else null
        },
    )
}

@Composable
private fun HtmlDetails(element: HtmlPlanElement, onClickCitation: (String) -> Unit) {
    val summaryElement = element.children.firstOrNull { it is HtmlPlanElement && it.tag == "summary" } as? HtmlPlanElement
    val summaryText = summaryElement?.text?.ifEmpty { "Details" } ?: "Details"
    val owner = LocalMarkdownOwner.current

    var expanded by remember(owner, element.path) { mutableStateOf(element.hasAttr("open")) }

    Column(modifier = Modifier.padding(vertical = 4.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = if (expanded) "▼ " else "▶ ")
            Text(text = summaryText, fontWeight = FontWeight.Medium)
        }
        if (expanded) {
            Column(modifier = Modifier.padding(start = 16.dp)) {
                element.children.fastForEach { child ->
                    if (!(child is HtmlPlanElement && child.tag == "summary")) {
                        HtmlBodyNode(child, onClickCitation)
                    }
                }
            }
        }
    }
}

@Composable
private fun HtmlProgress(element: HtmlPlanElement) {
    val value = element.attr("value").toFloatOrNull() ?: 0f
    val max = element.attr("max").toFloatOrNull()?.takeIf { it > 0 } ?: 100f
    val progress = (value / max).coerceIn(0f, 1f)

    val style = element.styleAttr
    val widthValue = parseCssDeclarations(style)["width"] ?: element.attr("width")

    val widthModifier = when {
        widthValue.endsWith("%") -> widthValue.removeSuffix("%").toFloatOrNull()
            ?.let { Modifier.fillMaxWidth(it / 100f) } ?: Modifier.fillMaxWidth()
        widthValue.endsWith("px") -> widthValue.removeSuffix("px").toIntOrNull()
            ?.let { Modifier.width(it.dp) } ?: Modifier.fillMaxWidth()
        widthValue.isNotEmpty() -> widthValue.toIntOrNull()
            ?.let { Modifier.width(it.dp) } ?: Modifier.fillMaxWidth()
        else -> Modifier.fillMaxWidth()
    }

    androidx.compose.material3.LinearProgressIndicator(
        progress = { progress },
        modifier = widthModifier.padding(vertical = 4.dp),
    )
}

// ---- Inline group rendering (for list items with mixed inline nodes) ----

/**
 * Renders a list of inline HtmlPlanNodes as a single Text composable with AnnotatedString.
 */
@Composable
private fun HtmlInlineGroup(nodes: List<HtmlPlanNode>, onClickCitation: (String) -> Unit) {
    if (nodes.isEmpty()) return
    val enableLatexRendering = LocalSettings.current.displaySetting.enableLatexRendering
    val colorScheme = MaterialTheme.colorScheme
    val textStyle = LocalTextStyle.current
    val density = LocalDensity.current
    val latexColorArgb = LocalContentColor.current.toArgb()
    val quoteStyle = rememberQuotedTextStyle()
    val findStyle = rememberFindHighlightStyle()

    val (annotatedString, inlineContents) = remember(
        nodes,
        enableLatexRendering,
        latexColorArgb,
        colorScheme,
        density,
        textStyle,
        onClickCitation,
        quoteStyle,
        findStyle,
    ) {
        val contents = mutableMapOf<String, InlineTextContent>()
        val text = buildAnnotatedString {
            nodes.fastForEach { node ->
                appendHtmlInlineNode(
                    node = node,
                    colorScheme = colorScheme,
                    inlineContents = contents,
                    density = density,
                    style = textStyle,
                    enableLatexRendering = enableLatexRendering,
                    latexColorArgb = latexColorArgb,
                    onClickCitation = onClickCitation,
                )
            }
        }.withQuotedTextHighlight(quoteStyle).withFindHighlight(findStyle)
        text to contents
    }

    if (annotatedString.isNotEmpty()) {
        val firstPath = nodes.first().path
        val pathArray = remember(firstPath) { firstPath.toIntArray() }
        val block = rememberTextBlock(annotatedString, *pathArray)
        Text(text = block.text, inlineContent = inlineContents, modifier = block.modifier, onTextLayout = block.onTextLayout)
    }
}

// ---- Inline-as-Composable rendering (for FlowRow mixed content) ----

@Composable
private fun HtmlInlineAsComposable(node: HtmlPlanNode, onClickCitation: (String) -> Unit) {
    when (node) {
        is HtmlPlanText -> {
            val text = node.text
            if (text.isNotEmpty()) PlainNodeText(node.path, text)
        }

        is HtmlPlanElement -> {
            when {
                node.tag == "img" -> {
                    val src = node.attr("src")
                    val alt = node.attr("alt")
                    if (src.isNotEmpty()) {
                        WorkspaceMarkdownImage(
                            url = src,
                            contentDescription = alt.takeIf { it.isNotEmpty() },
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .widthIn(min = 120.dp)
                                .heightIn(min = 120.dp),
                        )
                    }
                }

                node.tag == "span" && node.hasClass("math") && node.attr("inline") != "true" -> {
                    HtmlMathBlock(formula = node.text)
                }

                node.tag == "br" -> {
                    // handled by inline text
                }

                else -> {
                    val colorScheme = MaterialTheme.colorScheme
                    val textStyle = LocalTextStyle.current
                    val density = LocalDensity.current
                    val latexColorArgb = LocalContentColor.current.toArgb()
                    val enableLatexRendering = LocalSettings.current.displaySetting.enableLatexRendering
                    val (annotated, inlineContents) = remember(
                        node,
                        enableLatexRendering,
                        latexColorArgb,
                        colorScheme,
                        density,
                        textStyle,
                        onClickCitation,
                    ) {
                        val contents = mutableMapOf<String, InlineTextContent>()
                        val text = buildAnnotatedString {
                            appendHtmlInlineElement(
                                element = node,
                                colorScheme = colorScheme,
                                inlineContents = contents,
                                density = density,
                                style = textStyle,
                                enableLatexRendering = enableLatexRendering,
                                latexColorArgb = latexColorArgb,
                                onClickCitation = onClickCitation,
                            )
                        }
                        text to contents
                    }
                    val pathArray = remember(node.path) { node.path.toIntArray() }
                    val block = rememberTextBlock(annotated, *pathArray)
                    Text(text = block.text, inlineContent = inlineContents, modifier = block.modifier, onTextLayout = block.onTextLayout)
                }
            }
        }
    }
}

// ---- Inline AnnotatedString building ----

private fun AnnotatedString.Builder.appendHtmlInlineNode(
    node: HtmlPlanNode,
    colorScheme: androidx.compose.material3.ColorScheme,
    inlineContents: MutableMap<String, InlineTextContent>,
    density: Density,
    style: TextStyle,
    enableLatexRendering: Boolean,
    latexColorArgb: Int,
    onClickCitation: (String) -> Unit,
) {
    when (node) {
        is HtmlPlanText -> append(node.text)
        is HtmlPlanElement -> appendHtmlInlineElement(
            element = node,
            colorScheme = colorScheme,
            inlineContents = inlineContents,
            density = density,
            style = style,
            enableLatexRendering = enableLatexRendering,
            latexColorArgb = latexColorArgb,
            onClickCitation = onClickCitation,
        )
    }
}

private fun AnnotatedString.Builder.appendHtmlInlineElement(
    element: HtmlPlanElement,
    colorScheme: androidx.compose.material3.ColorScheme,
    inlineContents: MutableMap<String, InlineTextContent>,
    density: Density,
    style: TextStyle,
    enableLatexRendering: Boolean,
    latexColorArgb: Int,
    onClickCitation: (String) -> Unit,
) {
    val cssStyle = element.styleAttr.takeIf { it.isNotBlank() }?.let {
        parseInlineSpanStyle(
            style = it,
            density = density,
            baseFontSize = style.fontSize,
        )
    }

    fun recurseChildren(el: HtmlPlanElement, inheritedStyle: TextStyle = style) = el.children.fastForEach {
        appendHtmlInlineNode(
            node = it,
            colorScheme = colorScheme,
            inlineContents = inlineContents,
            density = density,
            style = inheritedStyle,
            enableLatexRendering = enableLatexRendering,
            latexColorArgb = latexColorArgb,
            onClickCitation = onClickCitation,
        )
    }

    fun appendStyledChildren(spanStyle: SpanStyle) = withStyle(spanStyle) {
        recurseChildren(element, style.merge(spanStyle.asTextStyle()))
    }

    fun appendElementChildren(tagStyle: SpanStyle = SpanStyle()) {
        val elementStyle = tagStyle.merge(cssStyle ?: SpanStyle())
        if (elementStyle == SpanStyle()) {
            recurseChildren(element)
        } else {
            appendStyledChildren(elementStyle)
        }
    }

    when (element.tag) {
        "b", "strong" -> appendElementChildren(SpanStyle(fontWeight = FontWeight.Bold))

        "i", "em" -> appendElementChildren(SpanStyle(fontStyle = FontStyle.Italic))

        "del", "s", "strike" -> appendElementChildren(SpanStyle(textDecoration = TextDecoration.LineThrough))

        "u" -> appendElementChildren(SpanStyle(textDecoration = TextDecoration.Underline))

        "code" -> withStyle(
            SpanStyle(
                fontFamily = JetbrainsMono,
                fontSize = 0.9.em,
                color = colorScheme.primary,
            ).merge(cssStyle ?: SpanStyle())
        ) {
            withAnnotation(QUOTE_HIGHLIGHT_SKIP_TAG, "") {
                append(' ')
                append(element.text)
                append(' ')
            }
        }

        "a" -> {
            val href = element.attr("href")
            val text = element.text
            when {
                text.startsWith("citation,") -> {
                    val domain = text.substringAfter("citation,")
                    val id = href
                    if (id.length == 6) {
                        inlineContents.putIfAbsent(
                            "citation:$id",
                            InlineTextContent(
                                placeholder = Placeholder(
                                    width = (domain.length * 7).sp,
                                    height = 1.em,
                                    placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter,
                                ),
                                children = {
                                    Box(
                                        modifier = Modifier
                                            .clickable { onClickCitation(id.trim()) }
                                            .fillMaxSize()
                                            .clip(CircleShape)
                                            .background(colorScheme.tertiaryContainer),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = domain,
                                            modifier = Modifier.wrapContentSize(),
                                            style = TextStyle(
                                                fontSize = 10.sp,
                                                lineHeight = 10.sp,
                                                fontFamily = JetbrainsMono,
                                                color = colorScheme.onTertiaryContainer,
                                                fontWeight = FontWeight.Medium,
                                            ),
                                        )
                                    }
                                },
                            ),
                        )
                        appendInlineContent("citation:$id")
                    }
                }

                href.isNotEmpty() -> {
                    val linkStyle = SpanStyle(
                        color = colorScheme.primary,
                        textDecoration = TextDecoration.Underline,
                    ).merge(cssStyle ?: SpanStyle())
                    withLink(LinkAnnotation.Url(href)) {
                        withStyle(linkStyle) {
                            recurseChildren(element, style.merge(linkStyle.asTextStyle()))
                        }
                    }
                }

                else -> appendElementChildren()
            }
        }

        "span" -> {
            if (element.hasClass("math") && element.attr("inline") == "true") {
                val formula = element.text
                if (enableLatexRendering) withSource(formula) {
                    val singleDrawable = getLatexDrawable(
                        latex = formula,
                        fontSize = with(density) { style.fontSize.toPx() },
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
                        withStyle(SpanStyle(fontFamily = FontFamily.Monospace, fontSize = 0.95.em)) {
                            append(formula)
                        }
                    }
                } else {
                    withStyle(SpanStyle(fontFamily = FontFamily.Monospace, fontSize = 0.95.em)) {
                        append(formula)
                    }
                }
            } else {
                appendElementChildren()
            }
        }

        "font" -> {
            val inlineStyle = buildFontTagStyle(
                element = element,
                density = density,
                baseFontSize = style.fontSize,
            )
            if (inlineStyle != null) {
                appendStyledChildren(inlineStyle)
            } else {
                appendElementChildren()
            }
        }

        "br" -> append("\n")

        else -> appendElementChildren()
    }
}

private fun SpanStyle.asTextStyle(): TextStyle {
    return TextStyle(
        color = color,
        fontSize = fontSize,
        fontWeight = fontWeight,
        fontStyle = fontStyle,
        fontFamily = fontFamily,
        letterSpacing = letterSpacing,
        background = background,
        textDecoration = textDecoration,
    )
}

private fun buildFontTagStyle(
    element: HtmlPlanElement,
    density: Density,
    baseFontSize: TextUnit,
): SpanStyle? {
    val color = element.attr("color").takeIf { it.isNotBlank() }?.let(::parseColor)
    val styleAttr = element.styleAttr.takeIf { it.isNotBlank() }?.let {
        parseInlineSpanStyle(
            style = it,
            density = density,
            baseFontSize = baseFontSize,
        )
    }
    val sizeAttr = element.attr("size").takeIf { it.isNotBlank() }?.let {
        parseLegacyFontSize(
            fontSize = it,
            density = density,
            baseFontSize = baseFontSize,
        )
    }

    var resolvedStyle = styleAttr ?: SpanStyle()
    color?.let { resolvedStyle = resolvedStyle.merge(SpanStyle(color = it)) }
    sizeAttr?.let { resolvedStyle = resolvedStyle.merge(SpanStyle(fontSize = it)) }

    return resolvedStyle.takeIf {
        color != null || styleAttr != null || sizeAttr != null
    }
}

private fun parseInlineSpanStyle(
    style: String,
    density: Density,
    baseFontSize: TextUnit,
): SpanStyle? {
    val properties = parseCssDeclarations(style)

    var hasStyle = false
    var spanStyle = SpanStyle()

    properties["color"]?.let { value ->
        parseColor(value)?.let {
            spanStyle = spanStyle.merge(SpanStyle(color = it))
            hasStyle = true
        }
    }

    properties["background-color"]?.let { value ->
        parseColor(value)?.let {
            spanStyle = spanStyle.merge(SpanStyle(background = it))
            hasStyle = true
        }
    }

    properties["font-weight"]?.let { value ->
        parseFontWeight(value)?.let {
            spanStyle = spanStyle.merge(SpanStyle(fontWeight = it))
            hasStyle = true
        }
    }

    properties["font-style"]?.let { value ->
        parseFontStyle(value)?.let {
            spanStyle = spanStyle.merge(SpanStyle(fontStyle = it))
            hasStyle = true
        }
    }

    properties["font-family"]?.let { value ->
        parseFontFamily(value)?.let {
            spanStyle = spanStyle.merge(SpanStyle(fontFamily = it))
            hasStyle = true
        }
    }

    properties["font-size"]?.let { value ->
        parseFontSize(
            fontSize = value,
            density = density,
            baseFontSize = baseFontSize,
        )?.let {
            spanStyle = spanStyle.merge(SpanStyle(fontSize = it))
            hasStyle = true
        }
    }

    properties["letter-spacing"]?.let { value ->
        parseSpacing(
            spacing = value,
            density = density,
            baseFontSize = baseFontSize,
        )?.let {
            spanStyle = spanStyle.merge(SpanStyle(letterSpacing = it))
            hasStyle = true
        }
    }

    properties["text-decoration"]?.let { value ->
        parseTextDecoration(value)?.let {
            spanStyle = spanStyle.merge(SpanStyle(textDecoration = it))
            hasStyle = true
        }
    }

    val backgroundValue = properties["background-color"] ?: properties["background"]
    backgroundValue?.let { value ->
        parseColor(value)?.let {
            spanStyle = spanStyle.merge(SpanStyle(background = it))
            hasStyle = true
        }
    }

    return spanStyle.takeIf { hasStyle }
}

private fun parseBlockTextStyle(
    style: String,
    density: Density,
    baseTextStyle: TextStyle,
): TextStyle? {
    val properties = parseCssDeclarations(style)

    val inlineStyle = parseInlineSpanStyle(
        style = style,
        density = density,
        baseFontSize = baseTextStyle.fontSize,
    )

    var hasStyle = inlineStyle != null
    var textStyle = TextStyle(
        color = inlineStyle?.color ?: Color.Unspecified,
        fontSize = inlineStyle?.fontSize ?: TextUnit.Unspecified,
        fontWeight = inlineStyle?.fontWeight,
        fontStyle = inlineStyle?.fontStyle,
        fontFamily = inlineStyle?.fontFamily,
        letterSpacing = inlineStyle?.letterSpacing ?: TextUnit.Unspecified,
        background = inlineStyle?.background ?: Color.Unspecified,
        textDecoration = inlineStyle?.textDecoration,
    )

    properties["line-height"]?.let { value ->
        parseLineHeight(
            lineHeight = value,
            density = density,
            baseFontSize = inlineStyle?.fontSize ?: baseTextStyle.fontSize,
        )?.let {
            textStyle = textStyle.merge(TextStyle(lineHeight = it))
            hasStyle = true
        }
    }

    properties["text-align"]?.let { value ->
        parseTextAlign(value)?.let {
            textStyle = textStyle.merge(TextStyle(textAlign = it))
            hasStyle = true
        }
    }

    return textStyle.takeIf { hasStyle }
}

private fun parseCssDeclarations(style: String): Map<String, String> {
    return style
        .split(";")
        .mapNotNull { property ->
            val parts = property.split(":", limit = 2)
            if (parts.size == 2) parts[0].trim().lowercase() to parts[1].trim() else null
        }
        .toMap()
}

private fun parseFontSize(
    fontSize: String,
    density: Density,
    baseFontSize: TextUnit,
): TextUnit? {
    val normalized = fontSize.trim().lowercase()
    if (normalized.isEmpty()) return null

    fun scaleBase(multiplier: Float): TextUnit? {
        if (!baseFontSize.isSpecified) return null
        return when (baseFontSize.type) {
            TextUnitType.Sp -> (baseFontSize.value * multiplier).sp
            TextUnitType.Em -> (baseFontSize.value * multiplier).em
            else -> null
        }
    }

    val absoluteKeywordScale = when (normalized) {
        "xx-small" -> 0.6f
        "x-small" -> 0.75f
        "small" -> 0.89f
        "medium" -> 1f
        "large" -> 1.2f
        "x-large" -> 1.5f
        "xx-large" -> 2f
        "smaller" -> 0.833f
        "larger" -> 1.2f
        else -> null
    }
    if (absoluteKeywordScale != null) {
        return scaleBase(absoluteKeywordScale)?.toCssTextSize()
    }

    return when {
        normalized.endsWith("sp") -> normalized.removeSuffix("sp").trim().toFloatOrNull()?.sp
        normalized.endsWith("px") -> normalized.removeSuffix("px").trim().toFloatOrNull()?.let {
            with(density) { it.toSp() }
        }

        // 换算成 sp：样式合并时 em 不会相对父级换算，原样留在样式里还会让行内公式按 sp 取像素时崩溃
        normalized.endsWith("em") -> normalized.removeSuffix("em").trim().toFloatOrNull()?.let(::scaleBase)
        normalized.endsWith("rem") -> normalized.removeSuffix("rem").trim().toFloatOrNull()?.let {
            if (baseFontSize.isSpecified && baseFontSize.type == TextUnitType.Sp) {
                (baseFontSize.value * it).sp
            } else {
                16.sp * it
            }
        }

        normalized.endsWith("%") -> normalized.removeSuffix("%").trim().toFloatOrNull()?.let {
            scaleBase(it / 100f)
        }

        else -> normalized.toFloatOrNull()?.let {
            with(density) { it.toSp() }
        }
    }?.toCssTextSize()
}

/** 负数、NaN 不是合法的字号、行高，忽略；过大的压到上限。 */
private fun TextUnit.toCssTextSize(): TextUnit? = when {
    !isSp || value.isNaN() || value < 0f -> null
    value > MAX_CSS_TEXT_SIZE_SP -> MAX_CSS_TEXT_SIZE_SP.sp
    else -> this
}

private fun parseSpacing(
    spacing: String,
    density: Density,
    baseFontSize: TextUnit,
): TextUnit? {
    val normalized = spacing.trim().lowercase()
    if (normalized.isEmpty()) return null

    return when {
        normalized.endsWith("sp") -> normalized.removeSuffix("sp").trim().toFloatOrNull()?.sp
        normalized.endsWith("px") -> normalized.removeSuffix("px").trim().toFloatOrNull()?.let {
            with(density) { it.toSp() }
        }

        normalized.endsWith("em") -> normalized.removeSuffix("em").trim().toFloatOrNull()?.em
        normalized.endsWith("rem") -> normalized.removeSuffix("rem").trim().toFloatOrNull()?.let {
            if (baseFontSize.isSpecified && baseFontSize.type == TextUnitType.Sp) {
                (baseFontSize.value * it).sp
            } else {
                16.sp * it
            }
        }

        normalized.endsWith("%") -> normalized.removeSuffix("%").trim().toFloatOrNull()?.let {
            if (!baseFontSize.isSpecified) return@let null
            when (baseFontSize.type) {
                TextUnitType.Sp -> (baseFontSize.value * it / 100f).sp
                TextUnitType.Em -> (baseFontSize.value * it / 100f).em
                else -> null
            }
        }

        else -> normalized.toFloatOrNull()?.let {
            with(density) { it.toSp() }
        }
    }
}

private fun parseLineHeight(
    lineHeight: String,
    density: Density,
    baseFontSize: TextUnit,
): TextUnit? {
    val normalized = lineHeight.trim().lowercase()
    if (normalized.isEmpty()) return null

    if (normalized.matches(NUMERIC_LINE_HEIGHT_REGEX)) {
        if (!baseFontSize.isSpecified) return null
        return when (baseFontSize.type) {
            TextUnitType.Sp -> (baseFontSize.value * normalized.toFloat()).sp
            TextUnitType.Em -> (baseFontSize.value * normalized.toFloat()).em
            else -> null
        }?.toCssTextSize()
    }

    return parseFontSize(
        fontSize = normalized,
        density = density,
        baseFontSize = baseFontSize,
    )
}

private fun parseLegacyFontSize(
    fontSize: String,
    density: Density,
    baseFontSize: TextUnit,
): TextUnit? {
    val normalized = fontSize.trim()
    val legacyScale = when (normalized) {
        "1" -> 0.625f
        "2" -> 0.8125f
        "3" -> 1f
        "4" -> 1.125f
        "5" -> 1.5f
        "6" -> 2f
        "7" -> 3f
        else -> null
    }
    if (legacyScale != null) {
        return parseFontSize(
            fontSize = "${legacyScale * 100}%",
            density = density,
            baseFontSize = if (baseFontSize.isSpecified) baseFontSize else 16.sp,
        )
    }

    if ((normalized.startsWith("+") || normalized.startsWith("-")) && baseFontSize.isSpecified) {
        val delta = normalized.toIntOrNull() ?: return null
        val adjustedLevel = (3 + delta).coerceIn(1, 7)
        return parseLegacyFontSize(
            fontSize = adjustedLevel.toString(),
            density = density,
            baseFontSize = baseFontSize,
        )
    }

    return parseFontSize(
        fontSize = normalized,
        density = density,
        baseFontSize = baseFontSize,
    )
}

private fun parseFontFamily(fontFamily: String): FontFamily? {
    val normalized = fontFamily
        .split(",")
        .map { it.trim().trim('"', '\'').lowercase() }
        .firstOrNull()
        ?: return null

    return when {
        normalized.contains("mono") || normalized.contains("courier") -> FontFamily.Monospace
        normalized.contains("serif") || normalized.contains("georgia") || normalized.contains("times") -> FontFamily.Serif
        normalized.contains("sans") || normalized.contains("arial") || normalized.contains("helvetica") -> FontFamily.SansSerif
        normalized.contains("cursive") -> FontFamily.Cursive
        else -> null
    }
}

private fun parseColor(colorString: String): Color? {
    return try {
        when {
            colorString.startsWith("#") -> {
                val hex = colorString.removePrefix("#")
                when (hex.length) {
                    6 -> Color("#$hex".toColorInt())
                    3 -> {
                        val r = hex[0].toString().repeat(2)
                        val g = hex[1].toString().repeat(2)
                        val b = hex[2].toString().repeat(2)
                        Color("#$r$g$b".toColorInt())
                    }

                    else -> null
                }
            }

            colorString.startsWith("rgb(") -> {
                val rgb = colorString.removePrefix("rgb(").removeSuffix(")")
                val values = rgb.split(",").map { it.trim().toIntOrNull() }
                if (values.size == 3 && values.all { it != null && it in 0..255 }) {
                    Color(values[0]!!, values[1]!!, values[2]!!)
                } else null
            }

            colorString.startsWith("rgba(") -> {
                val rgba = colorString.removePrefix("rgba(").removeSuffix(")")
                val values = rgba.split(",").map { it.trim() }
                if (values.size == 4) {
                    val r = values[0].toIntOrNull()
                    val g = values[1].toIntOrNull()
                    val b = values[2].toIntOrNull()
                    val a = values[3].toFloatOrNull()
                    if (r != null && g != null && b != null && a != null &&
                        r in 0..255 && g in 0..255 && b in 0..255 && a in 0f..1f
                    ) {
                        Color(r, g, b, (a * 255).toInt())
                    } else null
                } else null
            }

            else -> {
                when (colorString.lowercase()) {
                    "red" -> Color.Red
                    "green" -> Color.Green
                    "blue" -> Color.Blue
                    "black" -> Color.Black
                    "white" -> Color.White
                    "gray", "grey" -> Color.Gray
                    "yellow" -> Color.Yellow
                    "cyan" -> Color.Cyan
                    "magenta" -> Color.Magenta
                    "orange" -> Color(0xFFFFA500)
                    "purple" -> Color(0xFF800080)
                    "brown" -> Color(0xFFA52A2A)
                    "pink" -> Color(0xFFFFC0CB)
                    else -> null
                }
            }
        }
    } catch (_: Exception) {
        null
    }
}

private fun parseFontWeight(weightString: String): FontWeight? {
    return when (weightString.lowercase()) {
        "normal" -> FontWeight.Normal
        "bold" -> FontWeight.Bold
        "bolder" -> FontWeight.ExtraBold
        "lighter" -> FontWeight.Light
        "100" -> FontWeight.W100
        "200" -> FontWeight.W200
        "300" -> FontWeight.W300
        "400" -> FontWeight.W400
        "500" -> FontWeight.W500
        "600" -> FontWeight.W600
        "700" -> FontWeight.W700
        "800" -> FontWeight.W800
        "900" -> FontWeight.W900
        else -> null
    }
}

private fun parseFontStyle(fontStyle: String): FontStyle? {
    return when (fontStyle.lowercase()) {
        "italic", "oblique" -> FontStyle.Italic
        "normal" -> FontStyle.Normal
        else -> null
    }
}

private fun parseTextDecoration(textDecoration: String): TextDecoration? {
    val parts = textDecoration.lowercase().split(WHITESPACE_REGEX).filter { it.isNotBlank() }
    if (parts.isEmpty()) return null

    val decorations = buildList {
        if ("underline" in parts) add(TextDecoration.Underline)
        if ("line-through" in parts) add(TextDecoration.LineThrough)
    }

    return when (decorations.size) {
        0 -> null
        1 -> decorations.first()
        else -> TextDecoration.combine(decorations)
    }
}

private fun parseTextAlign(textAlign: String): TextAlign? {
    return when (textAlign.trim().lowercase()) {
        "left", "start" -> TextAlign.Start
        "right", "end" -> TextAlign.End
        "center" -> TextAlign.Center
        "justify" -> TextAlign.Justify
        else -> null
    }
}
