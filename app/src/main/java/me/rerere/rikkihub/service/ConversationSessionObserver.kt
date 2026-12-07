package me.rerere.rikkihub.service

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf

/**
 * Follow registry changes without creating a placeholder session for a passive observer: [select] of
 * whichever session currently serves the conversation, null while there is none.
 */
internal fun <T> observeSession(
    registryVersion: StateFlow<Long>,
    select: (ConversationSession) -> Flow<T>,
    sessionForId: () -> ConversationSession?,
): Flow<T?> = registryVersion.flatMapLatest {
    sessionForId()?.let(select) ?: flowOf(null)
}
