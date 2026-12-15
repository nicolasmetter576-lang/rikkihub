package me.rerere.rikkihub.data.board

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.cli.AcpLocalBridge
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.cli.str
import me.rerere.rikkihub.utils.JsonInstant

/** The same call arrives as a provider tool or a native tool inside the managed ACP bridge. */
internal fun UIMessagePart.Tool.isSynchronousCompanionRequest(): Boolean {
    if (isExecuted || isPending) return false
    val args = when {
        AcpParts.isAcpTool(this) -> bridgeArguments(AcpLocalBridge.NATIVE_PREFIX + "companion_request")
        toolName == "companion_request" -> inputAsJson() as? JsonObject
        else -> null
    }
    return args?.str("mode") == "sync"
}

private fun UIMessagePart.Tool.bridgeArguments(expected: String): JsonObject? {
    val raw = inputAsJson() as? JsonObject ?: return null
    val server = raw.str("ServerName") ?: raw.str("serverName") ?: raw.str("server_name")
    if (server != null && server != AcpLocalBridge.SERVER_NAME) return null
    val name = raw.str("ToolName") ?: raw.str("toolName") ?: raw.str("tool_name")
        ?: toolName.removePrefix(AcpParts.TOOL_PREFIX)
    if (name != expected) return null
    return when (val arguments = raw["Arguments"] ?: raw["arguments"]) {
        is JsonObject -> arguments
        is JsonPrimitive -> runCatching { JsonInstant.parseToJsonElement(arguments.content) as? JsonObject }.getOrNull()
        else -> raw
    }
}
