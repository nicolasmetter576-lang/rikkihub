package me.rerere.rikkihub.data.cli

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/** One ACP prompt. Only a committed wait can request termination of the next inference. */
internal class AgyHandoff {
    private val open = mutableSetOf<String>()
    private val stopped = CompletableDeferred<Boolean>()
    private var invocation = -1
    private var requested = false
    private var terminatedAt: Long? = null
    private var invalid = false

    @Synchronized
    fun waitCommitted() {
        requested = true
    }

    @Synchronized
    fun hook(event: String, payload: JsonObject, arrival: Long, idle: Boolean): Boolean {
        val callId = payload.obj("toolCall")?.str("id")
        when (event) {
            "PreToolUse" -> if (callId == null || !open.add(callId)) invalid = true
            "PostToolUse" -> {
                if (callId == null || !open.remove(callId)) invalid = true
                if (requested && payload["error"].isPresentAgyError()) invalid = true
            }
            "PreInvocation" -> {
                val number = (payload["invocationNum"] as? JsonPrimitive)?.intOrNull
                if (number != invocation + 1 || terminatedAt != null) invalid = true
                invocation = number ?: -1
                if (requested && !invalid && invocation > 0 && open.isEmpty() && idle && !stopped.isCompleted) {
                    terminatedAt = arrival
                    return true
                }
            }
            "Stop" -> {
                val termination = terminatedAt
                val matches = termination != null && arrival > termination && idle && open.isEmpty() &&
                    !payload["error"].isPresentAgyError() && payload.str("terminationReason") == "TERMINAL_CUSTOM_HOOK" &&
                    payload["fullyIdle"] == JsonPrimitive(true) && payload["continuationActive"] == JsonPrimitive(false)
                if (!stopped.complete(matches)) invalid = true
            }
        }
        return false
    }

    suspend fun finish(result: AcpPromptResult, idle: Boolean): AcpPromptResult {
        if (!synchronized(this) { requested } || result.stopReason == "cancelled") return result
        val endOk = result.agyEnd == null || result.agyEnd.kind == AcpPromptResult.AgyEnd.Kind.COMPLETE
        // Only drain a late hook response. The worker and its deadline are independent of this transport.
        val confirmed = idle && result.hasExplicitStopReason && result.stopReason == "end_turn" && endOk &&
            synchronized(this) { terminatedAt != null && !invalid && open.isEmpty() } &&
            withTimeoutOrNull(5_000L) { stopped.await() } == true && synchronized(this) { !invalid }
        return result.copy(parked = confirmed, handoffUncertain = !confirmed)
    }
}
