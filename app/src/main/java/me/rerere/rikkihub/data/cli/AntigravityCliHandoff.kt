package me.rerere.rikkihub.data.cli

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.Tool
import kotlin.uuid.Uuid

class CliHandoffException(val diagnostic: String) :
    IllegalStateException("工具调用未完整交接（未执行任何修改）")

class CliToolsUnavailableException(val toolCount: Int, val canSendWithoutTools: Boolean) :
    IllegalStateException("当前 CLI 环境或型号不支持工具（已开启 $toolCount 项工具）")

/** One prompt only. No business callbacks or approval state cross this boundary. */
internal class AntigravityCliHandoff(private val server: String, tools: List<Tool>) {
    data class Intent(val id: String, val name: String, val arguments: JsonObject)
    private data class Entry(
        val intent: Intent, val wireName: String, val stamp: String,
        var request: JsonElement? = null, var progress: JsonElement? = null, var posted: Boolean = false,
    )

    private val mcpPrefix = "mcp_${server}_"
    val exposed = tools.mapIndexed { index, tool ->
        // agy 1.5.31 checks the 64-character qualified name even for lazy call_mcp_tool permissions.
        val prefix = "rk_${index}_"
        val suffix = tool.name.replace(Regex("[^A-Za-z0-9_]"), "_").takeLast(64 - mcpPrefix.length - prefix.length)
        val wire = prefix + suffix
        wire to BridgeTool.Native(tool.name, tool.description, tool.parameters(), false) {
            error("CLI handoff cannot execute tools")
        }
    }.toMap()
    private val eager = exposed.keys.associateBy { mcpPrefix + it }

    fun owns(call: JsonObject): Boolean {
        val input = call.obj("rawInput") ?: call.obj("args")
        val name = call.str("name") ?: call.str("toolName")
        if (name in eager || name == null && call.str("title") in eager) return true
        return (name == null || name in WRAPPERS) && input?.str("ServerName") == server && input.str("ToolName") in exposed
    }

    private val entries = linkedMapOf<String, Entry>()
    private val order = linkedSetOf<String>()
    private val failedCalls = linkedMapOf<String, String>()
    private val stopped = CompletableDeferred<Unit>()
    private var invocation = -1
    private var terminating: Long? = null
    private var problem: String? = null
    private var emptyRetryTerminated = false
    private var pending = 0
    private var sealed = false
    private var expectStop = false
    private var observedStop: AgyStop? = null
    val hasCalls: Boolean
        get() = synchronized(this) { entries.isNotEmpty() || order.isNotEmpty() || failedCalls.isNotEmpty() || problem != null }

    @Synchronized
    fun expectStop(available: Boolean) {
        expectStop = available
    }

    val stopOutcome: AgyStop?
        get() = synchronized(this) { observedStop }

    private fun mergeStop(previous: AgyStop?, next: AgyStop): AgyStop = when {
        previous == null -> next
        previous.failure != null -> if (
            previous.failure == AgyCause.OTHER && next.failure != null && next.failure != AgyCause.OTHER
        ) next else previous
        next.failure != null -> next
        else -> previous
    }

    private fun validEntries(): Map<String, Entry> = entries.filterKeys { it !in failedCalls }
    private fun validOrder(): List<String> = order.filter { it !in failedCalls }
    private fun failCall(id: String, reason: String) {
        if (id !in failedCalls) failedCalls[id] = reason
    }

    @Synchronized
    fun invalidate(reason: String) {
        if (problem == null) problem = reason
    }

    @Synchronized
    fun observe(update: JsonObject) {
        if (update.str("sessionUpdate") !in setOf("tool_call", "tool_call_update")) return
        val id = update.str("toolCallId") ?: return invalidate("ACP toolCallId missing")
        if (update.str("sessionUpdate") == "tool_call") order.add(id)
        if (update.str("status") in setOf("failed", "cancelled")) {
            failCall(id, "ACP tool failed")
        }
    }

    @Synchronized
    fun hook(event: String, payload: JsonObject, arrival: Long): JsonObject = buildJsonObject {
        val call = payload.obj("toolCall")
        val id = call?.str("id")
        val failed = payload["error"].isPresentAgyError()
        when (event) {
            "PreToolUse" -> {
                val input = call?.obj("args")
                val direct = eager[call?.str("name")]
                val name = direct ?: input?.str("ToolName")?.takeIf {
                    call.str("name") in WRAPPERS &&
                        input.str("ServerName") == server
                }
                val args = if (direct != null) input else input?.obj("Arguments")
                val tool = exposed[name]
                if (sealed || invocation != 0 || terminating != null || stopped.isCompleted) {
                    invalidate("PreToolUse rejected")
                    put("decision", "deny")
                    return@buildJsonObject
                }
                if (name == null || tool == null || id.isNullOrBlank() || args == null || STAMP in args) {
                    if (!id.isNullOrBlank()) failCall(id, "PreToolUse rejected")
                    else invalidate("PreToolUse rejected")
                    put("decision", "deny")
                    return@buildJsonObject
                }
                if (id in failedCalls) {
                    put("decision", "deny")
                    return@buildJsonObject
                }
                val intent = Intent(id, tool.rawName, args)
                val entry = entries.getOrPut(id) { Entry(intent, name, Uuid.random().toString()) }
                if (entry.intent != intent || entry.wireName != name) {
                    failCall(id, "PreToolUse identity conflict")
                    put("decision", "deny")
                    return@buildJsonObject
                }
                put("decision", "allow")
                val stamped = JsonObject(args + (STAMP to JsonPrimitive(entry.stamp)))
                if (direct != null) put("overwrite", stamped)
                else putJsonObject("overwrite") { put("Arguments", stamped) }
            }
            "PostToolUse" -> {
                if (id.isNullOrBlank()) {
                    invalidate("PostToolUse failed or unmatched")
                } else {
                    val entry = entries[id]
                    if (entry?.request == null || failed) {
                        failCall(id, "PostToolUse failed or unmatched")
                    } else if (id !in failedCalls) {
                        entry.posted = true
                    }
                }
            }
            "PreInvocation" -> {
                val number = (payload["invocationNum"] as? JsonPrimitive)?.intOrNull
                if (number != invocation + 1 || terminating != null || stopped.isCompleted) invalidate("PreInvocation sequence")
                invocation = number ?: -1
                if (invocation != 0 || problem != null) {
                    val valid = validEntries()
                    if (invocation == 1 && pending == 0 && problem == null &&
                        entries.isEmpty() && order.isEmpty() && failedCalls.isEmpty()
                    ) {
                        emptyRetryTerminated = true
                    } else if (invocation != 1 || pending != 0 ||
                        (valid.isEmpty() && failedCalls.isEmpty()) ||
                        valid.values.any { !it.posted }
                    ) {
                        invalidate("PreInvocation before complete delivery")
                    }
                    terminating = arrival
                    put("terminationBehavior", "terminate")
                }
            }
            "Stop" -> {
                if (sealed) return@buildJsonObject
                val reason = payload.str("terminationReason")
                val snapshot = AgyStop(reason, stopCause(payload["error"], reason))
                observedStop = mergeStop(observedStop, snapshot)
                if (validEntries().isNotEmpty()) {
                    if (terminating?.let { arrival > it } != true || pending != 0 ||
                        reason != "TERMINAL_CUSTOM_HOOK" ||
                        payload["fullyIdle"] != JsonPrimitive(true) || payload["continuationActive"] != JsonPrimitive(false) ||
                        failed
                    ) invalidate("Stop mismatch")
                    if (!stopped.complete(Unit)) invalidate("Duplicate Stop")
                } else {
                    stopped.complete(Unit)
                }
            }
        }
    }

    @Synchronized
    fun receive(request: JsonElement, params: JsonObject, sessionId: String?): Boolean {
        val meta = params.obj("_meta")
        val args = params.obj("arguments")
        val stamp = args?.str(STAMP)
        val entry = entries.values.singleOrNull { it.stamp == stamp }
        val progress = meta?.get("progressToken")
        if (sealed || terminating != null || stopped.isCompleted || sessionId == null ||
            meta?.str("antigravity.google/conversation_id") != sessionId || entry == null
        ) {
            invalidate("MCP association conflict")
            return false
        }
        if (entry.intent.id in failedCalls) return false
        if (params.str("name") != entry.wireName || args == null || args - STAMP != entry.intent.arguments ||
            entry.request != null && (entry.request != request || entry.progress != progress) ||
            entries.values.any {
                it !== entry && it.intent.id !in failedCalls &&
                    (it.request == request || progress != null && it.progress == progress)
            }
        ) {
            failCall(entry.intent.id, "MCP association conflict")
            return false
        }
        entry.request = request
        entry.progress = progress
        pending++
        return true
    }

    @Synchronized
    fun acknowledged() { pending-- }

    suspend fun finish(result: AcpPromptResult): List<Intent> {
        val waitMs = synchronized(this) {
            val valid = validEntries()
            when {
                problem != null || stopped.isCompleted -> 0L
                valid.isNotEmpty() -> {
                    if (terminating == null) 0L
                    else {
                        val settled = result.hasExplicitStopReason && result.stopReason == "end_turn" &&
                            pending == 0 && valid.values.all { it.request != null && it.posted } &&
                            valid.keys == validOrder().toSet()
                        if (settled) SETTLED_STOP_GRACE_MS else INFLIGHT_STOP_TIMEOUT_MS
                    }
                }
                expectStop && !emptyRetryTerminated && result.stopReason.trim().lowercase() != "cancelled" &&
                    terminating == null && entries.isEmpty() && order.isEmpty() && failedCalls.isEmpty() ->
                    SETTLED_STOP_GRACE_MS
                else -> 0L
            }
        }
        if (waitMs > 0L) withTimeoutOrNull(waitMs) { stopped.await() }
        currentCoroutineContext().ensureActive()
        return synchronized(this) {
            if (sealed) throw CliHandoffException("Batch already issued")
            sealed = true
            problem?.let { throw CliHandoffException(it) }
            if (emptyRetryTerminated) throw CliSourceException("本机 CLI 未返回完整答复")
            val valid = validEntries()
            val ordered = validOrder()
            if (valid.isEmpty()) {
                failedCalls.values.firstOrNull()?.let { throw CliHandoffException(it) }
                if (order.isEmpty()) return@synchronized emptyList()
                throw CliHandoffException("Missing Stop, end_turn or ACP order")
            }
            val settled = terminating != null && pending == 0 && result.hasExplicitStopReason &&
                result.stopReason == "end_turn" && valid.keys == ordered.toSet() &&
                valid.values.all { it.request != null && it.posted }
            if (!settled) throw CliHandoffException("Missing Stop, end_turn or ACP order")
            ordered.map { valid.getValue(it).intent }
        }
    }

    private companion object {
        const val STAMP = "_rk_handoff"
        const val SETTLED_STOP_GRACE_MS = 250L
        const val INFLIGHT_STOP_TIMEOUT_MS = 5_000L
        val WRAPPERS = setOf("call_mcp_tool", "mcp_tool", "run_mcp_tool")
    }
}
