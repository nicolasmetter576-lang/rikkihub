package me.rerere.rikkihub.ui.pages.home

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.db.dao.MessageNodeDAO
import me.rerere.rikkihub.utils.JsonInstant
import kotlin.uuid.Uuid

internal const val HOME_PREVIEW_LOOKBACK_NODES = 8
private const val HOME_PREVIEW_MAX_LENGTH = 80

internal data class PreviewVersion(
    val restoreGeneration: String,
    val id: Uuid,
    val generation: Long,
    val revision: Long,
)

internal data class PreviewAttachmentLabels(
    val image: String,
    val video: String,
    val audio: String,
    val document: String,
)

private val PreviewMarkdownNoise = Regex("""\*{1,3}([^*]+)\*{1,3}|`+([^`]+)`+|\[([^\]]+)]\([^)]+\)|^#{1,6}\s+|^>\s+""", RegexOption.MULTILINE)
private val PreviewWhitespace = Regex("""\s+""")

internal fun extractPreviewFromRows(
    rows: List<MessageNodeDAO.NodeRow>,
    labels: PreviewAttachmentLabels,
): String {
    for (row in rows) {
        // 超出 INLINE_NODE_BYTES 的超大节点在 SQL 层返回 null，列表预览直接跳过不做分块全解
        val json = row.messages ?: continue
        val messages = decodePreviewMessages(json) ?: continue
        val message = messages.getOrNull(row.selectIndex) ?: continue
        if (message.isContextCheckpoint || message.isSynthetic) continue
        if (message.role != MessageRole.USER && message.role != MessageRole.ASSISTANT) continue

        val text = formatPreviewLine(message.toText())
        if (text.isNotEmpty()) return text

        val attachment = attachmentPreviewLabel(message, labels)
        if (attachment != null) return attachment
    }
    return ""
}

private fun decodePreviewMessages(json: String): List<UIMessage>? =
    runCatching { JsonInstant.decodeFromString<List<UIMessage>>(json) }.getOrNull()
        ?: runCatching { JsonInstant.decodeFromString<List<UIMessage>>(json.splitSqliteMergedSurrogates()) }
            .getOrNull()

private fun formatPreviewLine(raw: String): String {
    if (raw.isBlank()) return ""
    val bounded = safeTruncateUnicode(raw, HOME_PREVIEW_MAX_LENGTH * 12)
    val stripped = bounded.replace(PreviewMarkdownNoise) { match ->
        match.groupValues[1].ifEmpty {
            match.groupValues[2].ifEmpty { match.groupValues[3] }
        }
    }
    val collapsed = stripped.replace(PreviewWhitespace, " ").trim()
    if (collapsed.isEmpty()) return ""
    return safeTruncateUnicode(collapsed.replaceLoneSurrogates(), HOME_PREVIEW_MAX_LENGTH)
}

private fun attachmentPreviewLabel(
    message: UIMessage,
    labels: PreviewAttachmentLabels,
): String? {
    var hasImage = false
    var hasVideo = false
    var hasAudio = false
    var hasDocument = false
    for (part in message.parts) {
        when (part) {
            is UIMessagePart.Image -> if (part.url.isNotBlank()) hasImage = true
            is UIMessagePart.Video -> if (part.url.isNotBlank()) hasVideo = true
            is UIMessagePart.Audio -> if (part.url.isNotBlank()) hasAudio = true
            is UIMessagePart.Document -> if (part.url.isNotBlank()) hasDocument = true
            else -> Unit
        }
    }
    return when {
        hasImage -> "[${labels.image}]"
        hasVideo -> "[${labels.video}]"
        hasAudio -> "[${labels.audio}]"
        hasDocument -> "[${labels.document}]"
        else -> null
    }
}

internal fun safeTruncateUnicode(text: String, maxChars: Int): String {
    if (text.length <= maxChars) return text
    var end = maxChars
    if (end > 0 && text[end - 1].isHighSurrogate()) {
        end--
    }
    return text.substring(0, end)
}

internal fun String.replaceLoneSurrogates(): String {
    var builder: StringBuilder? = null
    var i = 0
    while (i < length) {
        val c = this[i]
        if (c.isHighSurrogate() && i + 1 < length && this[i + 1].isLowSurrogate()) {
            builder?.append(c)?.append(this[i + 1])
            i += 2
            continue
        }
        if (c.isSurrogate()) {
            if (builder == null) builder = StringBuilder(length).append(this, 0, i)
            builder.append('\uFFFD')
        } else {
            builder?.append(c)
        }
        i++
    }
    return builder?.toString() ?: this
}

internal fun String.splitSqliteMergedSurrogates(): String {
    var builder: StringBuilder? = null
    var i = 0
    while (i < length) {
        val c = this[i]
        if (c.isHighSurrogate() && i + 1 < length && this[i + 1].isLowSurrogate()) {
            val swallowed = (this[i + 1].code and 0x3FF).toChar()
            if (swallowed == '"' || swallowed == '\\') {
                if (builder == null) builder = StringBuilder(length).append(this, 0, i)
                builder.append('\uFFFD').append(swallowed)
            } else {
                builder?.append(c)?.append(this[i + 1])
            }
            i += 2
            continue
        }
        builder?.append(c)
        i++
    }
    return builder?.toString() ?: this
}
