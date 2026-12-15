package me.rerere.rikkihub.data.ai.tools

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

/** Approval is tied to a live request. Closing its turn revokes the request and drops both previews. */
internal class SpecialistApprovals {
    @Serializable
    data class Request(
        val id: String,
        val conversationId: String,
        val name: String,
        val global: Boolean,
        val operation: String,
        val path: String,
        val before: String?,
        val after: String?,
    )

    private val decisions = mutableMapOf<String, CompletableDeferred<Boolean>>()
    private val requests = MutableStateFlow<List<Request>>(emptyList())
    val pending = requests.asStateFlow()

    suspend fun ask(
        conversationId: String,
        name: String,
        global: Boolean,
        operation: String,
        path: String,
        before: String?,
        after: String?,
    ): Boolean {
        currentCoroutineContext().ensureActive()
        val id = Uuid.random().toString()
        val request = Request(id, conversationId, name, global, operation, path, before, after)
        val decision = CompletableDeferred<Boolean>()
        synchronized(decisions) {
            decisions[id] = decision
            requests.value += request
        }
        try {
            return decision.await()
        } finally {
            synchronized(decisions) {
                decisions.remove(id)
                requests.value = requests.value.filterNot { it.id == id }
            }
        }
    }

    fun resolve(conversationId: String, id: String, allow: Boolean): Boolean = synchronized(decisions) {
        val request = requests.value.firstOrNull { it.id == id && it.conversationId == conversationId } ?: return false
        decisions[id]?.complete(allow) == true
    }
}
