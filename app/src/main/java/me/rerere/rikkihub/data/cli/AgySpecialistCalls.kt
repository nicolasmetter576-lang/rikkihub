package me.rerere.rikkihub.data.cli

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.core.ToolExecutionContext
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.utils.JsonInstant
import kotlin.uuid.Uuid

/** ACP cards and HTTP calls arrive independently. Claim each exact argument set in arrival order. */
internal class AgySpecialistCalls(
    private val serverName: String,
    private val wireName: String,
    private val messageId: String,
) {
    private class Call(val args: JsonObject) {
        var acpId: String? = null
        var hookId: String? = null
        var claimed = false
        var metadata: JsonObject? = null
    }

    private fun arguments(input: JsonObject): JsonObject? {
        fun arg(vararg keys: String) = keys.firstNotNullOfOrNull { input[it] }
        if ((arg("ServerName", "serverName", "server_name") as? JsonPrimitive)?.contentOrNull != serverName) return null
        if ((arg("ToolName", "toolName", "tool_name") as? JsonPrimitive)?.contentOrNull != wireName) return null
        return when (val raw = arg("Arguments", "arguments")) {
            is JsonObject -> raw
            is JsonPrimitive -> raw.contentOrNull?.let { runCatching { JsonInstant.parseToJsonElement(it) as? JsonObject }.getOrNull() }
            else -> null
        }
    }

    private val calls = mutableListOf<Call>()
    private val cards = HashMap<String, Call>()

    @Synchronized
    fun onHook(id: String, input: JsonObject) {
        val args = arguments(input) ?: return
        if (calls.any { it.hookId == id }) return
        val call = calls.firstOrNull { it.acpId == id && it.args == args }
            ?: calls.firstOrNull { it.hookId == null && !it.claimed && it.args == args }
            ?: Call(args).also(calls::add)
        call.hookId = id
    }

    @Synchronized
    fun onCard(event: JsonObject) {
        val id = (event["toolCallId"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() } ?: return
        val status = (event["status"] as? JsonPrimitive)?.content
        val existing = cards[id]
        if (existing != null) {
            if (!existing.claimed && (status == "completed" || status == "failed")) {
                cards.remove(id)
                calls.remove(existing)
            }
            return
        }
        val input = (event["rawInput"] ?: event["args"]) as? JsonObject ?: return
        val args = arguments(input) ?: return
        val call = calls.firstOrNull { it.hookId == id && it.args == args }
            ?: calls.firstOrNull { it.acpId == null && it.args == args }
            ?: Call(args).also(calls::add)
        call.acpId?.let { cards.remove(it) }
        call.acpId = id
        if (!call.claimed && (status == "completed" || status == "failed")) calls.remove(call)
        else cards[id] = call
    }

    @Synchronized
    fun bind(name: String, args: JsonObject, changed: () -> Unit): ToolExecutionContext? {
        if (name != wireName) return null
        val call = calls.firstOrNull { !it.claimed && it.args == args } ?: Call(args).also(calls::add)
        call.claimed = true
        return ToolExecutionContext(
            toolCallId = call.acpId ?: call.hookId ?: Uuid.random().toString(),
            messageId = messageId,
            publishMetadataCallback = { metadata ->
                currentCoroutineContext().ensureActive()
                synchronized(this) { call.metadata = metadata }
                changed()
            },
        )
    }

    @Synchronized
    fun apply(message: UIMessage): UIMessage {
        if (calls.none { it.metadata != null }) return message
        var updated: MutableList<UIMessagePart>? = null
        for (index in message.parts.indices) {
            val part = message.parts[index] as? UIMessagePart.Tool ?: continue
            val metadata = cards[part.toolCallId]?.metadata ?: continue
            val current = part.metadata
            if (current != null && metadata.all { (key, value) -> current[key] === value }) continue
            if (updated == null) updated = message.parts.toMutableList()
            updated[index] = part.copy(metadata = JsonObject(current.orEmpty() + metadata))
        }
        return if (updated == null) message else message.copy(parts = updated)
    }
}
