package me.rerere.ai.ui

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.core.MessageRole
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid

private const val THINK_OPEN_TAG = "<think>"
private const val THINK_CLOSE_TAG = "</think>"
private const val DEFAULT_CLOSED_THINK_CACHE_SLOTS = 4

/**
 * Per-stream/transformer LRU cache for messages whose leading `<think>...</think>` prefix
 * has already closed, avoiding re-parsing the prefix and preserving the original
 * [UIMessagePart.Reasoning] instance and [UIMessagePart.Reasoning.finishedAt] across
 * subsequent body delta frames.
 */
class ThinkTagClosedCache(private val maxSlots: Int = DEFAULT_CLOSED_THINK_CACHE_SLOTS) {
    private data class Key(
        val messageId: Uuid,
        val textPartIndex: Int,
    )

    internal class State(
        val closeEndOffset: Int,
        val closedPrefix: String,
        val reasoning: UIMessagePart.Reasoning,
    )

    private val entries = object : LinkedHashMap<Key, State>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, State>?): Boolean =
            size > maxSlots
    }

    fun clear() {
        synchronized(entries) {
            entries.clear()
        }
    }

    internal fun lookup(messageId: Uuid, textPartIndex: Int, text: String): State? {
        val key = Key(messageId, textPartIndex)
        val cached = synchronized(entries) { entries[key] } ?: return null
        return if (
            text.length >= cached.closeEndOffset &&
            text.regionMatches(0, cached.closedPrefix, 0, cached.closeEndOffset)
        ) {
            cached
        } else {
            null
        }
    }

    internal fun put(
        messageId: Uuid,
        textPartIndex: Int,
        closeEndOffset: Int,
        closedPrefix: String,
        reasoning: UIMessagePart.Reasoning,
    ) {
        val key = Key(messageId, textPartIndex)
        val state = State(
            closeEndOffset = closeEndOffset,
            closedPrefix = closedPrefix,
            reasoning = reasoning,
        )
        synchronized(entries) {
            entries[key] = state
        }
    }
}

/**
 * Extracts a leading `<think>...</think>` block from the first non-blank [UIMessagePart.Text]
 * of assistant messages that do not already carry native [UIMessagePart.Reasoning] parts.
 *
 * Returns `this` without allocating a new list when no message changes.
 */
fun List<UIMessage>.transformThinkTags(
    now: Instant = Clock.System.now(),
    generationFinished: Boolean,
    closedCache: ThinkTagClosedCache? = null,
): List<UIMessage> {
    var transformed: ArrayList<UIMessage>? = null
    for (i in indices) {
        val message = this[i]
        val updated = message.transformSingleMessageThinkTags(now, generationFinished, closedCache)
        if (updated !== message) {
            if (transformed == null) {
                transformed = ArrayList(size)
                for (j in 0 until i) {
                    transformed.add(this[j])
                }
            }
            transformed.add(updated)
        } else {
            transformed?.add(message)
        }
    }
    return transformed ?: this
}

private fun UIMessage.transformSingleMessageThinkTags(
    now: Instant,
    generationFinished: Boolean,
    closedCache: ThinkTagClosedCache?,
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
        val cached = closedCache.lookup(id, textPartIndex, text)
        if (cached != null) {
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
        closedCache?.put(
            messageId = id,
            textPartIndex = textPartIndex,
            closeEndOffset = closeEndOffset,
            closedPrefix = text.substring(0, closeEndOffset),
            reasoning = reasoning,
        )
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
