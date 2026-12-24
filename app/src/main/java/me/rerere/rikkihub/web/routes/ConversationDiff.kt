package me.rerere.rikkihub.web.routes

import me.rerere.rikkihub.data.model.Conversation

/**
 * Conversation fields rendered above/around the message list. When any of these
 * change, clients need a full snapshot; node diffs alone cannot express them.
 */
internal fun Conversation.sameMetadataAs(other: Conversation): Boolean {
    return id == other.id &&
            generation == other.generation &&
            replyEpoch == other.replyEpoch &&
            replyAnchorIds == other.replyAnchorIds &&
            assistantId == other.assistantId &&
            title == other.title &&
            chatSuggestions == other.chatSuggestions &&
            isPinned == other.isPinned &&
            customSystemPrompt == other.customSystemPrompt &&
            modeInjectionIds == other.modeInjectionIds &&
            lorebookIds == other.lorebookIds &&
            diceIds == other.diceIds &&
            workspaceCwd == other.workspaceCwd &&
            workspaceCwdScoped == other.workspaceCwdScoped &&
            folderId == other.folderId &&
            characterId == other.characterId &&
            cliSession == other.cliSession &&
            compression == other.compression &&
            createAt == other.createAt
}

/**
 * Indices of message nodes that changed between this (previous) conversation and
 * [current], compared by reference — generation updates only replace the nodes
 * they touch, so unchanged nodes keep their identity and can be skipped without
 * re-serializing them.
 *
 * A removed or replaced node or a changed selection also invalidates the following prefixes.
 */
internal fun Conversation.changedNodeIndices(current: Conversation): List<Int>? {
    if (messageNodes === current.messageNodes) return emptyList()
    if (current.messageNodes.size < messageNodes.size) return null

    var changed: MutableList<Int>? = null
    for (index in current.messageNodes.indices) {
        val previousNode = messageNodes.getOrNull(index)
        val node = current.messageNodes[index]
        if (previousNode === node) continue
        if (previousNode != null && (previousNode.id != node.id || previousNode.selectIndex != node.selectIndex ||
                previousNode.currentMessage.id != node.currentMessage.id)
        ) return null
        if (changed == null) changed = mutableListOf()
        changed.add(index)
    }
    return changed.orEmpty()
}
