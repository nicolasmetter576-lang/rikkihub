package me.rerere.rikkihub.ui.hooks

import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.SettingsWriteFailure
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.isWorkspaceLocked
import me.rerere.rikkihub.data.model.normalizeWorkspaceIds
import me.rerere.rikkihub.data.model.workspaceIds
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.service.WorkspaceTarget
import kotlin.uuid.Uuid

// Both assistant-level and conversation-level workspace mutations can outlive the sheet that triggered them.
// Conversation lock/selection state is isolated by conversationId so switching chats never leaks across chats.
internal class WorkspaceSelection private constructor(
    val workspaceIds: List<Uuid>,
    val locked: Boolean?,
    private val seen: SettingsStore.WorkspaceExpectation?,
    private val committedAssistant: CompletableDeferred<SettingsStore.WorkspaceCommit>?,
    private val committedConversation: CompletableDeferred<WorkspaceTarget>?,
) {
    val workspaceId: Uuid?
        get() = workspaceIds.firstOrNull()

    val operation = Uuid.random()
    private var superseded = false
    private var submittedFrom = seen

    data class FailedChange(
        val message: String,
        val retry: () -> Unit,
    )

    suspend fun resolve(target: WorkspaceTarget): WorkspaceTarget {
        if (committedConversation != null) {
            val result = committedConversation.await()
            if (superseded || result.assistantId != target.assistantId) {
                throw MutationConflictException("WORKSPACE_CHANGED")
            }
            return result
        }
        val result = requireNotNull(committedAssistant).await()
        if (superseded || result.assistant.id != target.assistantId) {
            throw MutationConflictException("WORKSPACE_CHANGED")
        }
        val nextIds = result.assistant.workspaceIds
        val nextPrimary = nextIds.firstOrNull()
        val primaryChanged = target.workspaceId != nextPrimary
        val resolvedBindingId = if (target.bindingId.startsWith("unlock:")) {
            val prefix = target.bindingId.substringBeforeLast(':')
            "$prefix:${result.bindingId}"
        } else {
            result.bindingId
        }
        return target.copy(
            workspaceId = nextPrimary,
            extraWorkspaceIds = if (nextIds.size > 1) nextIds.drop(1) else emptyList(),
            bindingId = resolvedBindingId,
            workspaceCwd = if (primaryChanged) null else target.workspaceCwd,
            workspaceCwdScoped = if (primaryChanged) true else target.workspaceCwdScoped,
        )
    }

    companion object {
        private val pendingByAssistant = mutableStateMapOf<Uuid, WorkspaceSelection>()
        private val pendingByConversation = mutableStateMapOf<Uuid, WorkspaceSelection>()
        private val failedByConversation = mutableStateMapOf<Uuid, FailedChange>()

        fun pendingFor(assistantId: Uuid): WorkspaceSelection? = pendingByAssistant[assistantId]

        fun pendingForConversation(conversationId: Uuid): WorkspaceSelection? = pendingByConversation[conversationId]

        fun pendingFor(conversation: Conversation): WorkspaceSelection? =
            pendingByConversation[conversation.id]
                ?: if (!conversation.isWorkspaceLocked) pendingByAssistant[conversation.assistantId] else null

        fun pendingFor(target: WorkspaceTarget, conversationId: Uuid): WorkspaceSelection? =
            pendingByConversation[conversationId]
                ?: if (!target.locked) pendingByAssistant[target.assistantId] else null

        fun failureForConversation(conversationId: Uuid): FailedChange? = failedByConversation[conversationId]

        fun clearConversationFailure(conversationId: Uuid) {
            failedByConversation.remove(conversationId)
        }

        fun select(
            store: SettingsStore,
            scope: AppScope,
            assistant: Assistant,
            bindingId: String,
            workspaceIds: List<Uuid>,
            workspaces: Collection<WorkspaceEntity> = emptyList(),
        ) {
            val id = assistant.id
            val normalized = if (workspaces.isEmpty()) {
                workspaceIds.distinct()
            } else {
                normalizeWorkspaceIds(workspaceIds, workspaces, preserveUnknown = true)
            }
            val previous = pendingByAssistant[id]
            val selected = if (previous == null) assistant.workspaceIds else previous.workspaceIds
            if (selected == normalized) return
            val seen = SettingsStore.WorkspaceExpectation(
                workspaceId = assistant.workspaceId,
                bindingId = bindingId,
                extraWorkspaceIds = assistant.extraWorkspaceIds,
            )
            val deferred = CompletableDeferred<SettingsStore.WorkspaceCommit>()
            val change = WorkspaceSelection(
                workspaceIds = normalized,
                locked = null,
                seen = seen,
                committedAssistant = deferred,
                committedConversation = null,
            )
            previous?.superseded = true
            pendingByAssistant[id] = change
            scope.launch {
                try {
                    val expected = if (previous == null) seen else {
                        val last = try {
                            previous.committedAssistant!!.await()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                        if (last == null) {
                            seen
                        } else {
                            val after = SettingsStore.WorkspaceExpectation(
                                workspaceId = last.assistant.workspaceId,
                                bindingId = last.bindingId,
                                extraWorkspaceIds = last.assistant.extraWorkspaceIds,
                            )
                            if (seen != previous.seen && seen != previous.submittedFrom && seen != after) {
                                throw MutationConflictException("WORKSPACE_CHANGED")
                            }
                            after
                        }
                    }
                    change.submittedFrom = expected
                    val result = try {
                        store.changeWorkspaces(id, normalized, expected, change.operation)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // A lost response is recoverable only from this operation's durable receipt.
                        val current = store.settingsSnapshot()
                        val bound = current.getAssistantById(id) ?: throw e
                        if (current.workspaceBindingOperation(id) != change.operation.toString() ||
                            bound.workspaceIds != normalized
                        ) throw e
                        SettingsStore.WorkspaceCommit(bound, current.workspaceBinding(id), change.operation.toString())
                    }
                    if (result.assistant.id != id || result.assistant.workspaceIds != normalized ||
                        result.bindingOperation != change.operation.toString()
                    ) throw MutationConflictException("WORKSPACE_CHANGED")
                    deferred.complete(result)
                } catch (e: CancellationException) {
                    deferred.cancel(e)
                    throw e
                } catch (e: Exception) {
                    deferred.completeExceptionally(e)
                    if (!change.superseded) store.writeFailures.tryEmit(
                        SettingsWriteFailure.of(e) ?: SettingsWriteFailure.UNAVAILABLE
                    )
                } finally {
                    if (pendingByAssistant[id] === change) pendingByAssistant.remove(id)
                }
            }
        }

        fun changeConversation(
            chatService: ChatService,
            scope: AppScope,
            conversationId: Uuid,
            expected: WorkspaceTarget,
            locked: Boolean,
            ids: List<Uuid>?,
            displayIds: List<Uuid>,
            workspaces: Collection<WorkspaceEntity> = emptyList(),
            folderId: Uuid? = null,
            initialTitle: String? = null,
            formatError: (Exception) -> String,
            onError: (Exception, String) -> Unit,
            onRetry: () -> Unit,
        ) {
            val normalizedDisplay = if (workspaces.isEmpty()) {
                displayIds.distinct()
            } else {
                normalizeWorkspaceIds(displayIds, workspaces, preserveUnknown = true)
            }
            val normalizedIds = ids?.let { raw ->
                if (workspaces.isEmpty()) raw.distinct()
                else normalizeWorkspaceIds(raw, workspaces, preserveUnknown = true)
            }
            val previous = pendingByConversation[conversationId]
            val assistantPending = if (previous == null && !expected.locked) {
                pendingByAssistant[expected.assistantId]
            } else null

            failedByConversation.remove(conversationId)
            val deferred = CompletableDeferred<WorkspaceTarget>()
            val change = WorkspaceSelection(
                workspaceIds = normalizedDisplay,
                locked = locked,
                seen = null,
                committedAssistant = null,
                committedConversation = deferred,
            )
            previous?.superseded = true
            pendingByConversation[conversationId] = change

            scope.launch {
                try {
                    val baseTarget = when {
                        previous != null -> try {
                            previous.committedConversation!!.await()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            expected
                        }
                        assistantPending != null -> try {
                            assistantPending.resolve(expected)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            expected
                        }
                        else -> expected
                    }
                    val committed = chatService.changeWorkspaceSelection(
                        conversationId = conversationId,
                        expected = baseTarget,
                        locked = locked,
                        ids = normalizedIds,
                        operation = change.operation,
                        expectedAssistantId = baseTarget.assistantId,
                        folderId = folderId,
                        initialTitle = initialTitle,
                    )
                    deferred.complete(committed)
                } catch (e: CancellationException) {
                    deferred.cancel(e)
                    throw e
                } catch (e: Exception) {
                    deferred.completeExceptionally(e)
                    if (!change.superseded) {
                        val message = formatError(e)
                        failedByConversation[conversationId] = FailedChange(message = message, retry = onRetry)
                        onError(e, message)
                    }
                } finally {
                    if (pendingByConversation[conversationId] === change) {
                        pendingByConversation.remove(conversationId)
                    }
                }
            }
        }
    }
}
