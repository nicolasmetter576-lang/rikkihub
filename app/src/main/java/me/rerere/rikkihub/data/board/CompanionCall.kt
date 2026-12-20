package me.rerere.rikkihub.data.board

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.cli.AcpLocalBridge
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.cli.str
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.service.WorkRun
import me.rerere.rikkihub.data.ai.tools.issuedWorkspaceIdentity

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

private fun UIMessagePart.Tool.bridgeArguments(expected: String, allowWorker: Boolean = false): JsonObject? {
    val raw = inputAsJson() as? JsonObject ?: return null
    val server = raw.str("ServerName") ?: raw.str("serverName") ?: raw.str("server_name")
    if (server != null && server != AcpLocalBridge.SERVER_NAME &&
        !(allowWorker && (server.startsWith("rikkihub-steward-") || server.startsWith("rikkihub-specialist-")))
    ) return null
    val name = raw.str("ToolName") ?: raw.str("toolName") ?: raw.str("tool_name")
        ?: toolName.removePrefix(AcpParts.TOOL_PREFIX)
    if (name != expected) return null
    return when (val arguments = raw["Arguments"] ?: raw["arguments"]) {
        is JsonObject -> arguments
        is JsonPrimitive -> runCatching { JsonInstant.parseToJsonElement(arguments.content) as? JsonObject }.getOrNull()
        else -> raw
    }
}

internal data class WorkContact(
    val action: String,
    val text: String?,
    val eventId: String?,
    val error: String?,
)

internal fun UIMessagePart.Tool.workContact(): WorkContact? {
    val args = when {
        toolName == "coordinate" && issuedWorkspaceIdentity == null -> inputAsJson() as? JsonObject
        AcpParts.isAcpTool(this) -> bridgeArguments(AcpLocalBridge.NATIVE_PREFIX + "coordinate", allowWorker = true)
        else -> null
    } ?: return null
    val action = args.str("action")?.takeIf { it in setOf("ask", "reply", "status", "wait", "wake", "message") } ?: return null
    val result = output.filterIsInstance<UIMessagePart.Text>().firstOrNull()
    val event = result?.metadata?.str(WorkRun.RECEIPT) ?: result?.text?.trim()?.trim('"')
        ?.takeIf { it.length == 64 && it.all { ch -> ch.isDigit() || ch in 'a'..'f' } }
    val error = result?.text?.takeIf { it.startsWith("{") }?.let { raw ->
        runCatching { (JsonInstant.parseToJsonElement(raw) as? JsonObject)?.str("error") }.getOrNull()
    }
    return WorkContact(action, args.str("text"), event, error)
}
