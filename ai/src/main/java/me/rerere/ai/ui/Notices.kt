package me.rerere.ai.ui

import me.rerere.ai.core.MessageRole

/**
 * Expands internal [UIMessagePart.Notice] parts into ordinary [UIMessagePart.Text] parts in place
 * before sending a request to any provider, and merges adjacent `USER` messages whenever a
 * notice-only message borders another `USER` message so no gateway ever sees a `notice` part or
 * consecutive `user` turns introduced by a notice.
 */
fun List<UIMessage>.expandNoticesForRequest(): List<UIMessage> {
    if (none { message -> message.parts.any { it is UIMessagePart.Notice } }) {
        return this
    }
    val expanded = ArrayList<UIMessage>(size)
    var lastWasNoticeOnly = false
    for (message in this) {
        val hasNotice = message.parts.any { it is UIMessagePart.Notice }
        val currentIsNoticeOnly = message.isNoticeOnly()
        val mapped = if (!hasNotice) {
            message
        } else {
            val nextParts = ArrayList<UIMessagePart>(message.parts.size)
            for (part in message.parts) {
                if (part is UIMessagePart.Notice) {
                    if (part.text.isNotBlank()) {
                        nextParts.add(UIMessagePart.Text(part.text))
                    }
                } else {
                    nextParts.add(part)
                }
            }
            if (nextParts.isEmpty() && currentIsNoticeOnly) {
                continue
            }
            message.copy(parts = nextParts)
        }
        val previous = expanded.lastOrNull()
        if (
            previous != null &&
            previous.role == MessageRole.USER &&
            mapped.role == MessageRole.USER &&
            (lastWasNoticeOnly || currentIsNoticeOnly)
        ) {
            val base = if (currentIsNoticeOnly) previous else mapped
            expanded[expanded.lastIndex] = base.copy(parts = previous.parts + mapped.parts)
            lastWasNoticeOnly = lastWasNoticeOnly && currentIsNoticeOnly
        } else {
            expanded.add(mapped)
            lastWasNoticeOnly = currentIsNoticeOnly
        }
    }
    return expanded
}

/**
 * Strips notice-only messages and [UIMessagePart.Notice] parts for legacy compatibility exports
 * while leaving all other parts and unknown extensions intact.
 */
fun List<UIMessage>.stripNoticesForLegacyExport(): List<UIMessage> {
    if (none { message -> message.parts.any { it is UIMessagePart.Notice } }) {
        return this
    }
    val result = ArrayList<UIMessage>(size)
    for (message in this) {
        if (message.isNoticeOnly()) continue
        if (message.parts.none { it is UIMessagePart.Notice }) {
            result.add(message)
        } else {
            val remaining = message.parts.filterNot { it is UIMessagePart.Notice }
            if (remaining.isNotEmpty()) {
                result.add(message.copy(parts = remaining))
            }
        }
    }
    return result
}
