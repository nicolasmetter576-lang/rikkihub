package me.rerere.rikkihub.data.board

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.cli.AcpLocalBridge
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.utils.JsonInstant

/** The same call arrives as a provider tool or a native tool inside the managed ACP bridge. */
internal fun UIMessagePart.Tool.isSynchronousCompanionRequest(): Boolean {
    if (isExecuted || isPending) return false
    val acp = AcpParts.isAcpTool(this)
    if (!acp && toolName != "companion_request") return false
    val raw = runCatching { JsonInstant.parseToJsonElement(input) as? JsonObject }.getOrNull() ?: return false
    fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.content
    val args = if (acp) {
        val server = raw.string("ServerName") ?: raw.string("serverName") ?: raw.string("server_name")
        if (server != null && server != AcpLocalBridge.SERVER_NAME) return false
        val name = raw.string("ToolName") ?: raw.string("toolName") ?: raw.string("tool_name")
            ?: toolName.removePrefix(AcpParts.TOOL_PREFIX)
        if (name != AcpLocalBridge.NATIVE_PREFIX + "companion_request") return false
        when (val arguments = raw["Arguments"] ?: raw["arguments"]) {
            is JsonObject -> arguments
            is JsonPrimitive -> runCatching { JsonInstant.parseToJsonElement(arguments.content) as? JsonObject }.getOrNull()
            else -> raw
        }
    } else raw
    return args?.string("mode") == "sync"
}
