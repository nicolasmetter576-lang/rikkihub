package me.rerere.rikkihub.ui.hooks

import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.SettingsWriteFailure
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.service.WorkspaceTarget
import kotlin.uuid.Uuid

// Both selectors can disappear before the user sends from the original conversation.
internal class WorkspaceSelection private constructor(
    val workspaceId: Uuid?,
    private val seen: SettingsStore.WorkspaceExpectation,
) {
    val operation = Uuid.random()
    private val committed = CompletableDeferred<SettingsStore.WorkspaceCommit>()
    private var superseded = false
    private var submittedFrom = seen

    suspend fun resolve(target: WorkspaceTarget): WorkspaceTarget {
        val result = committed.await()
        if (superseded || result.assistant.id != target.assistantId) throw MutationConflictException("WORKSPACE_CHANGED")
        return target.copy(
            workspaceId = workspaceId, bindingId = result.bindingId, workspaceCwd = null, workspaceCwdScoped = true,
        )
    }

    companion object {
        private val pending = mutableStateMapOf<Uuid, WorkspaceSelection>()

        fun pendingFor(assistantId: Uuid) = pending[assistantId]

        fun select(
            store: SettingsStore, scope: AppScope, assistant: Assistant, bindingId: String, workspaceId: Uuid?,
        ) {
            val id = assistant.id
            val previous = pending[id]
            val selected = if (previous == null) assistant.workspaceId else previous.workspaceId
            if (selected == workspaceId) return
            val seen = SettingsStore.WorkspaceExpectation(assistant.workspaceId, bindingId)
            val change = WorkspaceSelection(workspaceId, seen)
            previous?.superseded = true
            pending[id] = change
            scope.launch {
                try {
                    val expected = if (previous == null) seen else {
                        val last = previous.committed.await()
                        val after = SettingsStore.WorkspaceExpectation(last.assistant.workspaceId, last.bindingId)
                        if (seen != previous.seen && seen != previous.submittedFrom && seen != after) {
                            throw MutationConflictException("WORKSPACE_CHANGED")
                        }
                        after
                    }
                    change.submittedFrom = expected
                    val result = try {
                        store.changeWorkspace(id, workspaceId, expected, change.operation) { _, bound -> bound }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // A lost response is recoverable only from this operation's durable receipt.
                        val current = store.settingsSnapshot()
                        val bound = current.getAssistantById(id) ?: throw e
                        if (current.workspaceBindingOperation(id) != change.operation.toString() || bound.workspaceId != workspaceId) throw e
                        SettingsStore.WorkspaceCommit(bound, current.workspaceBinding(id), change.operation.toString())
                    }
                    if (result.assistant.id != id || result.assistant.workspaceId != workspaceId ||
                        result.bindingOperation != change.operation.toString()
                    ) throw MutationConflictException("WORKSPACE_CHANGED")
                    change.committed.complete(result)
                } catch (e: CancellationException) {
                    change.committed.cancel(e)
                    throw e
                } catch (e: Exception) {
                    change.committed.completeExceptionally(e)
                    if (!change.superseded) store.writeFailures.tryEmit(
                        if (e is MutationConflictException) SettingsWriteFailure.CONFLICT else SettingsWriteFailure.UNAVAILABLE
                    )
                } finally {
                    if (pending[id] === change) pending.remove(id)
                }
            }
        }
    }
}
