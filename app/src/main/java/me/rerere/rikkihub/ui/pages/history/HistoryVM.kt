package me.rerere.rikkihub.ui.pages.history

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.getCurrentAssistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.service.ChatService
import kotlin.uuid.Uuid

private const val TAG = "HistoryVM"

class HistoryVM(
    private val conversationRepo: ConversationRepository,
    private val settingsStore: SettingsStore,
    private val chatService: ChatService,
) : ViewModel() {
    val assistant = settingsStore.settingsFlow
        .map { it.getCurrentAssistant() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val conversations = assistant.flatMapLatest { assistant ->
        if (assistant == null) flowOf(emptyList()) else conversationRepo.getConversationsOfAssistant(assistant.id)
    }.catch {
        Log.e(TAG, "Error: ${it.message}")
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    // Serializes delete and its undo: an undo tapped right away still runs after the delete.
    private val deletions = Mutex()

    fun deleteConversations(
        conversations: List<Conversation>,
        discardDocuments: Boolean,
        onComplete: (Map<Uuid, Long>) -> Unit,
    ) {
        viewModelScope.launch {
            val deleted = deletions.withLock {
                conversations.mapNotNull { conversation ->
                    try {
                        var deletion: Pair<Uuid, Long>? = null
                        conversationRepo.deleteConversation(conversation, discardDocuments = discardDocuments) { current ->
                            deletion = current.id to (current.generation + 1)
                            current.generation == conversation.generation && current.assistantId == conversation.assistantId
                        }
                        deletion
                    } catch (_: MutationConflictException) {
                        null
                    }
                }.toMap()
            }
            onComplete(deleted)
        }
    }

    /** Undo of [deleteConversations]: the conversations come back unchanged, in their old places. */
    fun undoDelete(deleted: Map<Uuid, Long>, onConflict: () -> Unit) {
        viewModelScope.launch {
            var failed = false
            deletions.withLock {
                for ((id, generation) in deleted) {
                    try {
                        chatService.restoreConversation(id, expectedGeneration = generation)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Cannot restore $id: ${e.javaClass.simpleName}")
                        failed = true
                    }
                }
            }
            if (failed) onConflict()
        }
    }

    fun togglePinStatus(conversationId: Uuid) {
        viewModelScope.launch {
            chatService.toggleConversationPin(conversationId)
        }
    }

    fun getPinnedConversations(): Flow<List<Conversation>> =
        conversationRepo.getPinnedConversations()
}
