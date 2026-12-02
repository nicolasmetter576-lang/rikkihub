package me.rerere.rikkihub.data.ai.transformers

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid

private const val THINK_OPEN_TAG = "<think>"
private const val THINK_CLOSE_TAG = "</think>"
private const val CLOSED_THINK_CACHE_SLOTS = 4

private data class ClosedThinkKey(
    val messageId: Uuid,
    val textPartIndex: Int,
)

private class ClosedThinkState(
    val closeEndOffset: Int,
    val closedPrefix: String,
    val reasoning: UIMessagePart.Reasoning,
)

// 部分供应商不会返回reasoning parts, 所以需要这个transformer
object ThinkTagTransformer : OutputMessageTransformer {
    private val closedCache = object : LinkedHashMap<ClosedThinkKey, ClosedThinkState>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ClosedThinkKey, ClosedThinkState>?): Boolean =
            size > CLOSED_THINK_CACHE_SLOTS
    }

    internal fun clearCache() {
        synchronized(closedCache) {
            closedCache.clear()
        }
    }

    override suspend fun visualTransform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        return messages.transformThinkTags(
            now = Clock.System.now(),
            generationFinished = false,
            closedCache = closedCache,
        )
    }

    override suspend fun onGenerationFinish(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        return messages.transformThinkTags(
            now = Clock.System.now(),
            generationFinished = true,
            closedCache = null,
        )
    }
}

internal fun List<UIMessage>.transformThinkTags(
    now: Instant,
    generationFinished: Boolean,
): List<UIMessage> = transformThinkTags(
    now = now,
    generationFinished = generationFinished,
    closedCache = null,
)

private fun List<UIMessage>.transformThinkTags(
    now: Instant,
    generationFinished: Boolean,
    closedCache: LinkedHashMap<ClosedThinkKey, ClosedThinkState>?,
): List<UIMessage> {
    var anyChanged = false
    val transformed = map { message ->
        val updated = message.transformSingleMessageThinkTags(now, generationFinished, closedCache)
        if (updated !== message) anyChanged = true
        updated
    }
    return if (anyChanged) transformed else this
}

private fun UIMessage.transformSingleMessageThinkTags(
    now: Instant,
    generationFinished: Boolean,
    closedCache: LinkedHashMap<ClosedThinkKey, ClosedThinkState>?,
): UIMessage {
    if (role != MessageRole.ASSISTANT) {
        return this
    }
    if (hasPart<UIMessagePart.Reasoning>()) {
        return if (generationFinished && parts.any { it is UIMessagePart.Reasoning && it.finishedAt == null }) {
            copy(
                parts = parts.map { part ->
                    if (part is UIMessagePart.Reasoning && part.finishedAt == null) {
                        part.copy(finishedAt = now)
                    } else {
                        part
                    }
                }
            )
        } else {
            this
        }
    }

    val textPartIndex = parts.indexOfFirst { part ->
        part is UIMessagePart.Text && part.text.isNotBlank()
    }
    val textPart = parts.getOrNull(textPartIndex) as? UIMessagePart.Text
        ?: return this
    val text = textPart.text

    if (closedCache != null) {
        val key = ClosedThinkKey(id, textPartIndex)
        val cached = synchronized(closedCache) { closedCache[key] }
        if (cached != null &&
            text.length >= cached.closeEndOffset &&
            text.regionMatches(0, cached.closedPrefix, 0, cached.closeEndOffset)
        ) {
            val strippedText = textPart.copy(text = text.substring(cached.closeEndOffset))
            return replaceTextWithReasoningAndText(textPartIndex, cached.reasoning, strippedText)
        }
    }

    var wsEnd = 0
    while (wsEnd < text.length && text[wsEnd].isWhitespace()) {
        wsEnd++
    }
    if (!text.startsWith(THINK_OPEN_TAG, startIndex = wsEnd)) {
        return this
    }

    val contentStart = wsEnd + THINK_OPEN_TAG.length
    val closeIdx = text.indexOf(THINK_CLOSE_TAG, startIndex = contentStart)
    val reasoning: UIMessagePart.Reasoning
    val strippedText: UIMessagePart.Text
    if (closeIdx < 0) {
        reasoning = UIMessagePart.Reasoning(
            reasoning = text.substring(contentStart).trim(),
            createdAt = createdAt.toInstant(timeZone = TimeZone.currentSystemDefault()),
            finishedAt = if (generationFinished) now else null,
        )
        strippedText = textPart.copy(text = "")
    } else {
        val closeEndOffset = closeIdx + THINK_CLOSE_TAG.length
        reasoning = UIMessagePart.Reasoning(
            reasoning = text.substring(contentStart, closeIdx).trim(),
            createdAt = createdAt.toInstant(timeZone = TimeZone.currentSystemDefault()),
            finishedAt = now,
        )
        strippedText = textPart.copy(text = text.substring(closeEndOffset))
        if (closedCache != null) {
            val key = ClosedThinkKey(id, textPartIndex)
            val state = ClosedThinkState(
                closeEndOffset = closeEndOffset,
                closedPrefix = text.substring(0, closeEndOffset),
                reasoning = reasoning,
            )
            synchronized(closedCache) {
                closedCache[key] = state
            }
        }
    }

    return replaceTextWithReasoningAndText(textPartIndex, reasoning, strippedText)
}

private fun UIMessage.replaceTextWithReasoningAndText(
    textPartIndex: Int,
    reasoning: UIMessagePart.Reasoning,
    strippedText: UIMessagePart.Text,
): UIMessage = copy(
    parts = buildList(parts.size + 1) {
        addAll(parts.subList(0, textPartIndex))
        add(reasoning)
        add(strippedText)
        addAll(parts.subList(textPartIndex + 1, parts.size))
    }
)
