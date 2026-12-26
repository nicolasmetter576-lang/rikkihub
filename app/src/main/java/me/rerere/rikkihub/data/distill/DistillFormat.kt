package me.rerere.rikkihub.data.distill

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Writing style preference for generated style-guide prose (affects model extraction). */
@Serializable
enum class DistillWritingStyle {
    @SerialName("follow_template")
    FOLLOW_TEMPLATE,

    @SerialName("cohesive_guide")
    COHESIVE_GUIDE,

    @SerialName("itemized_rules")
    ITEMIZED_RULES,
}

/** Visual heading style rendered into assistant-facing block text (local presentation). */
@Serializable
enum class DistillHeadingStyle {
    @SerialName("none")
    NONE,

    @SerialName("h2")
    H2,

    @SerialName("h3")
    H3,

    @SerialName("bold")
    BOLD,

    @SerialName("bracket")
    BRACKET,

    @SerialName("plain")
    PLAIN,

    @SerialName("custom")
    CUSTOM,
}

/** Separator between a block's rendered heading and its body text. */
@Serializable
enum class DistillHeadingBodySpacing {
    @SerialName("single_newline")
    SINGLE_NEWLINE,

    @SerialName("blank_line")
    BLANK_LINE,

    @SerialName("inline_colon")
    INLINE_COLON,
}

/** Paragraph line-break formatting inside a block's body text. */
@Serializable
enum class DistillParagraphSpacing {
    @SerialName("preserve")
    PRESERVE,

    @SerialName("single_newline")
    SINGLE_NEWLINE,

    @SerialName("blank_line")
    BLANK_LINE,
}

/** List marker normalization applied to a block's body text. */
@Serializable
enum class DistillListStyle {
    @SerialName("preserve")
    PRESERVE,

    @SerialName("bullet_dash")
    BULLET_DASH,

    @SerialName("bullet_dot")
    BULLET_DOT,

    @SerialName("numbered")
    NUMBERED,

    @SerialName("plain_lines")
    PLAIN_LINES,
}

/** Separator inserted between rendered blocks when combining into a single text view. */
@Serializable
enum class DistillBlockSeparator {
    @SerialName("blank_line")
    BLANK_LINE,

    @SerialName("single_newline")
    SINGLE_NEWLINE,

    @SerialName("horizontal_rule")
    HORIZONTAL_RULE,

    @SerialName("custom")
    CUSTOM,
}

/**
 * Per-block formatting exception. Any non-null field takes precedence over the template's global
 * [DistillOutputFormat].
 */
@Serializable
data class DistillBlockFormatOverride(
    val writingStyle: DistillWritingStyle? = null,
    val headingStyle: DistillHeadingStyle? = null,
    val customHeadingTemplate: String? = null,
    val showHeadingNumber: Boolean? = null,
    val headingBodySpacing: DistillHeadingBodySpacing? = null,
    val paragraphSpacing: DistillParagraphSpacing? = null,
    val listStyle: DistillListStyle? = null,
    val includeInOutput: Boolean? = null,
) {
    val isEmpty: Boolean
        get() = writingStyle == null &&
            headingStyle == null &&
            customHeadingTemplate == null &&
            showHeadingNumber == null &&
            headingBodySpacing == null &&
            paragraphSpacing == null &&
            listStyle == null &&
            includeInOutput == null

    /** Overlay [other] on top of this override; non-null fields in [other] win. */
    fun mergedWith(other: DistillBlockFormatOverride?): DistillBlockFormatOverride {
        if (other == null) return this
        return DistillBlockFormatOverride(
            writingStyle = other.writingStyle ?: writingStyle,
            headingStyle = other.headingStyle ?: headingStyle,
            customHeadingTemplate = other.customHeadingTemplate ?: customHeadingTemplate,
            showHeadingNumber = other.showHeadingNumber ?: showHeadingNumber,
            headingBodySpacing = other.headingBodySpacing ?: headingBodySpacing,
            paragraphSpacing = other.paragraphSpacing ?: paragraphSpacing,
            listStyle = other.listStyle ?: listStyle,
            includeInOutput = other.includeInOutput ?: includeInOutput,
        )
    }
}

/**
 * Output format configuration for the generated style-guide text delivered to writing assistants.
 * Distinct from the 7th block ("格式" / `format`), which describes how the novel itself is typeset.
 */
@Serializable
data class DistillOutputFormat(
    val writingStyle: DistillWritingStyle = DistillWritingStyle.FOLLOW_TEMPLATE,
    val headingStyle: DistillHeadingStyle = DistillHeadingStyle.H2,
    val customHeadingTemplate: String = "## {{title}}",
    val showHeadingNumber: Boolean = false,
    val headingBodySpacing: DistillHeadingBodySpacing = DistillHeadingBodySpacing.SINGLE_NEWLINE,
    val paragraphSpacing: DistillParagraphSpacing = DistillParagraphSpacing.PRESERVE,
    val listStyle: DistillListStyle = DistillListStyle.PRESERVE,
    val blockSeparator: DistillBlockSeparator = DistillBlockSeparator.BLANK_LINE,
    val customBlockSeparator: String = "\n\n---\n\n",
) {
    fun resolveBlockSeparator(): String = when (blockSeparator) {
        DistillBlockSeparator.BLANK_LINE -> "\n\n"
        DistillBlockSeparator.SINGLE_NEWLINE -> "\n"
        DistillBlockSeparator.HORIZONTAL_RULE -> "\n\n---\n\n"
        DistillBlockSeparator.CUSTOM -> customBlockSeparator
    }

    fun resolveForBlock(override: DistillBlockFormatOverride?): ResolvedDistillBlockFormat =
        ResolvedDistillBlockFormat(
            writingStyle = override?.writingStyle ?: writingStyle,
            headingStyle = override?.headingStyle ?: headingStyle,
            customHeadingTemplate = override?.customHeadingTemplate ?: customHeadingTemplate,
            showHeadingNumber = override?.showHeadingNumber ?: showHeadingNumber,
            headingBodySpacing = override?.headingBodySpacing ?: headingBodySpacing,
            paragraphSpacing = override?.paragraphSpacing ?: paragraphSpacing,
            listStyle = override?.listStyle ?: listStyle,
            includeInOutput = override?.includeInOutput ?: true,
        )

    /**
     * Returns true when switching from this format to [other] changes prose writing style
     * (requiring user-triggered re-extraction) rather than pure local presentation.
     */
    fun requiresReExtractionComparedTo(other: DistillOutputFormat): Boolean =
        writingStyle != other.writingStyle
}

@Serializable
data class ResolvedDistillBlockFormat(
    val writingStyle: DistillWritingStyle,
    val headingStyle: DistillHeadingStyle,
    val customHeadingTemplate: String,
    val showHeadingNumber: Boolean,
    val headingBodySpacing: DistillHeadingBodySpacing,
    val paragraphSpacing: DistillParagraphSpacing,
    val listStyle: DistillListStyle,
    val includeInOutput: Boolean,
)

/** Minimal block payload accepted by [DistillFormatRenderer] for preview, copy, and assistant merge. */
@Serializable
data class DistillFormatBlockInput(
    val blockId: String,
    val blockKey: String? = null,
    val title: String,
    val content: String,
    val enabled: Boolean = true,
    val formatOverride: DistillBlockFormatOverride? = null,
)

/** Single assistant-ready prompt entry produced by local formatting. */
@Serializable
data class DistillRenderedEntry(
    val blockId: String,
    val blockKey: String? = null,
    val title: String,
    val entryName: String,
    val rawContent: String,
    val renderedContent: String,
    val enabled: Boolean = true,
    val isSample: Boolean = false,
    val orderIndex: Int = 0,
)

/** Full "交给写作助手" local preview: per-entry list in exact order plus combined plain-text view. */
@Serializable
data class DistillAssistantPreview(
    val entries: List<DistillRenderedEntry>,
    val combinedText: String,
    val isSample: Boolean,
    val blockSeparator: String,
    val omittedDisabledCount: Int = 0,
    val omittedEmptyCount: Int = 0,
)

/**
 * Pure local formatter for rendering style-guide blocks into assistant prompt entries and combined
 * text. Never parses combined text back into blocks, so arbitrary user separators, headings, and
 * literal braces/symbols are preserved without interference.
 */
object DistillFormatRenderer {
    // Explicit escaped braces for Android ICU compatibility.
    private val CUSTOM_HEADING_TOKEN_REGEX = Regex("""\{\{(title|index)\}\}""")
    private val LIST_LINE_REGEX = Regex("""^([ \t]*)(?:[-*+•·][ \t]+|[0-9]+[.、)][ \t]+)(.*)$""")

    /**
     * Render a single block's heading line. Single-pass non-recursive substitution ensures any
     * literal `{{...}}` inside [title] is preserved verbatim.
     */
    fun renderHeading(
        title: String,
        displayIndex: Int,
        format: ResolvedDistillBlockFormat,
    ): String {
        if (format.headingStyle == DistillHeadingStyle.NONE) return ""
        if (format.headingStyle == DistillHeadingStyle.CUSTOM) {
            return CUSTOM_HEADING_TOKEN_REGEX.replace(format.customHeadingTemplate) { match ->
                when (match.groupValues[1]) {
                    "title" -> title
                    "index" -> displayIndex.toString()
                    else -> match.value
                }
            }
        }
        val label = when {
            format.showHeadingNumber && title.isNotEmpty() -> "$displayIndex. $title"
            format.showHeadingNumber -> "$displayIndex."
            title.isEmpty() -> return ""
            else -> title
        }
        return when (format.headingStyle) {
            DistillHeadingStyle.NONE -> ""
            DistillHeadingStyle.H2 -> "## $label"
            DistillHeadingStyle.H3 -> "### $label"
            DistillHeadingStyle.BOLD -> "**$label**"
            DistillHeadingStyle.BRACKET -> "【$label】"
            DistillHeadingStyle.PLAIN -> label
            DistillHeadingStyle.CUSTOM -> label
        }
    }

    /**
     * Format a block's body text according to [format]. When both list and paragraph spacing are
     * [DistillListStyle.PRESERVE] and [DistillParagraphSpacing.PRESERVE], returns [rawContent]
     * untouched.
     */
    fun formatBody(rawContent: String, format: ResolvedDistillBlockFormat): String {
        if (rawContent.isEmpty()) return ""
        if (format.listStyle == DistillListStyle.PRESERVE &&
            format.paragraphSpacing == DistillParagraphSpacing.PRESERVE
        ) {
            return rawContent
        }
        val normalized = rawContent.replace("\r\n", "\n").replace('\r', '\n')
        val listAdjusted = applyListStyle(normalized, format.listStyle)
        return applyParagraphSpacing(listAdjusted, format.paragraphSpacing)
    }

    fun renderBlock(
        title: String,
        rawContent: String,
        format: ResolvedDistillBlockFormat,
        displayIndex: Int = 1,
    ): String {
        val heading = renderHeading(title, displayIndex, format)
        val body = formatBody(rawContent, format)
        if (heading.isEmpty()) return body
        if (body.isEmpty()) return heading
        val glue = when (format.headingBodySpacing) {
            DistillHeadingBodySpacing.SINGLE_NEWLINE -> "\n"
            DistillHeadingBodySpacing.BLANK_LINE -> "\n\n"
            DistillHeadingBodySpacing.INLINE_COLON -> "："
        }
        return "$heading$glue$body"
    }

    fun renderBlock(
        input: DistillFormatBlockInput,
        baseFormat: DistillOutputFormat,
        displayIndex: Int = 1,
    ): String {
        val resolved = baseFormat.resolveForBlock(input.formatOverride)
        return renderBlock(input.title, input.content, resolved, displayIndex)
    }

    /**
     * Render blocks into assistant-ready entries and combined text in exact input order.
     * Block-level [DistillFormatBlockInput.formatOverride] always overrides [outputFormat].
     */
    fun renderAssistantPreview(
        blocks: List<DistillFormatBlockInput>,
        outputFormat: DistillOutputFormat,
        isSample: Boolean = false,
        includeDisabled: Boolean = false,
        includeEmpty: Boolean = false,
    ): DistillAssistantPreview {
        val entries = ArrayList<DistillRenderedEntry>(blocks.size)
        var omittedDisabled = 0
        var omittedEmpty = 0
        for (block in blocks) {
            val resolved = outputFormat.resolveForBlock(block.formatOverride)
            val active = block.enabled && resolved.includeInOutput
            if (!active && !includeDisabled) {
                omittedDisabled++
                continue
            }
            if (block.content.isBlank() && !includeEmpty) {
                omittedEmpty++
                continue
            }
            val displayIndex = entries.size + 1
            val rendered = renderBlock(
                title = block.title,
                rawContent = block.content,
                format = resolved,
                displayIndex = displayIndex,
            )
            entries.add(
                DistillRenderedEntry(
                    blockId = block.blockId,
                    blockKey = block.blockKey,
                    title = block.title,
                    entryName = block.title,
                    rawContent = block.content,
                    renderedContent = rendered,
                    enabled = active,
                    isSample = isSample,
                    orderIndex = entries.size,
                ),
            )
        }
        val separator = outputFormat.resolveBlockSeparator()
        val combined = entries.joinToString(separator) { it.renderedContent }
        return DistillAssistantPreview(
            entries = entries,
            combinedText = combined,
            isSample = isSample,
            blockSeparator = separator,
            omittedDisabledCount = omittedDisabled,
            omittedEmptyCount = omittedEmpty,
        )
    }

    private fun applyListStyle(text: String, listStyle: DistillListStyle): String {
        if (listStyle == DistillListStyle.PRESERVE) return text
        val lines = text.split('\n')
        val anyListLine = lines.any { LIST_LINE_REGEX.matches(it) }
        var itemIndex = 0
        return lines.joinToString("\n") { line ->
            if (line.isBlank()) {
                return@joinToString line
            }
            val match = LIST_LINE_REGEX.matchEntire(line)
            if (match != null) {
                val indent = match.groupValues[1]
                val body = match.groupValues[2]
                itemIndex++
                formatListLine(indent, body, itemIndex, listStyle)
            } else if (!anyListLine && listStyle != DistillListStyle.PLAIN_LINES) {
                val indent = line.takeWhile { it == ' ' || it == '\t' }
                val body = line.substring(indent.length)
                itemIndex++
                formatListLine(indent, body, itemIndex, listStyle)
            } else {
                itemIndex = 0
                line
            }
        }
    }

    private fun formatListLine(
        indent: String,
        body: String,
        index: Int,
        listStyle: DistillListStyle,
    ): String = when (listStyle) {
        DistillListStyle.PRESERVE -> "$indent$body"
        DistillListStyle.BULLET_DASH -> "$indent- $body"
        DistillListStyle.BULLET_DOT -> "$indent• $body"
        DistillListStyle.NUMBERED -> "$indent$index. $body"
        DistillListStyle.PLAIN_LINES -> "$indent$body"
    }

    private fun applyParagraphSpacing(
        text: String,
        spacing: DistillParagraphSpacing,
    ): String = when (spacing) {
        DistillParagraphSpacing.PRESERVE -> text
        DistillParagraphSpacing.SINGLE_NEWLINE -> {
            val nonBlankLines = text.split('\n').filter { it.isNotBlank() }
            nonBlankLines.joinToString("\n")
        }
        DistillParagraphSpacing.BLANK_LINE -> {
            val nonBlankLines = text.split('\n').filter { it.isNotBlank() }
            if (nonBlankLines.size <= 1) return nonBlankLines.firstOrNull().orEmpty()
            buildString {
                nonBlankLines.forEachIndexed { idx, line ->
                    if (idx > 0) {
                        val prevIsList = LIST_LINE_REGEX.matches(nonBlankLines[idx - 1])
                        val currIsList = LIST_LINE_REGEX.matches(line)
                        append(if (prevIsList && currIsList) "\n" else "\n\n")
                    }
                    append(line)
                }
            }
        }
    }
}
