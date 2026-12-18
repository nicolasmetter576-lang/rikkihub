package me.rerere.rikkihub.ui.components.message.tools

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.res.stringResource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ComputerTerminal01
import me.rerere.hugeicons.stroke.FileEdit
import me.rerere.hugeicons.stroke.FileView
import me.rerere.hugeicons.stroke.Globe02
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Task01
import me.rerere.hugeicons.stroke.Tools
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.cli.AcpLocalBridge
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.ui.components.richtext.DiffView
import me.rerere.rikkihub.ui.modifier.shimmer

internal val UIMessagePart.Tool.acpMetadata: JsonObject?
    get() = metadata?.get(AcpParts.META_KEY) as? JsonObject

/**
 * Tool calls of a workspace CLI (`acp_*`, see [AcpParts]): the agent's own title, an icon by ACP
 * kind, file diffs from the call's content, otherwise the output text.
 */
object AcpToolUI : ToolUIRenderer {
    private const val SUMMARY_MAX_LINES = 8

    override val toolName: String = AcpParts.TOOL_PREFIX

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    override fun icon(context: ToolUIContext): ImageVector = when (context.tool.acpMetadata?.text("kind")) {
        "execute" -> HugeIcons.ComputerTerminal01
        "edit", "delete", "move" -> HugeIcons.FileEdit
        "read" -> HugeIcons.FileView
        "search" -> HugeIcons.Search01
        "fetch" -> HugeIcons.Globe02
        "plan" -> HugeIcons.Task01
        else -> HugeIcons.Tools
    }

    @Composable
    override fun title(context: ToolUIContext): String {
        val title = friendlyBridgeTitle(context.tool) ?: AcpParts.titleOf(context.tool)
        return if (AcpParts.status(context.tool) == "cancelled") {
            "${stringResource(R.string.cli_tool_cancelled)} · $title"
        } else title
    }

    @Composable
    private fun friendlyBridgeTitle(tool: UIMessagePart.Tool): String? {
        if (tool.toolName != "acp_call_mcp_tool" && tool.toolName != "call_mcp_tool") return null
        val argsObj = remember(tool.input) {
            runCatching { Json.parseToJsonElement(tool.input) }.getOrNull() as? JsonObject
        } ?: return null
        val server = (argsObj["ServerName"] ?: argsObj["serverName"] ?: argsObj["server_name"])
            ?.let { (it as? JsonPrimitive)?.contentOrNull } ?: return null
        val exposed = (argsObj["ToolName"] ?: argsObj["toolName"] ?: argsObj["tool_name"])
            ?.let { (it as? JsonPrimitive)?.contentOrNull } ?: return null
        val innerArgs = (argsObj["Arguments"] ?: argsObj["arguments"]) as? JsonObject
        if (server == AcpLocalBridge.SERVER_NAME || server.startsWith("rikkihub-steward-") ||
            server.startsWith("rikkihub-board-") || server.startsWith("rikkihub-specialist-")
        ) {
            when (exposed) {
                AcpLocalBridge.WAIT_NAME -> return stringResource(R.string.companion_wait_task)
                "rk__read_result" -> {
                    val page = (innerArgs?.get("page") as? JsonPrimitive)?.intOrNull ?: return null
                    return stringResource(R.string.companion_read_result, page)
                }
                "rk__tool_info" -> return stringResource(R.string.companion_tool_info, innerArgs?.text("name") ?: return null)
            }
        }
        if (server.startsWith("rikkihub-steward-") && exposed == "rk__workspace_read_file") {
            val path = innerArgs?.text("path") ?: return null
            return "RikkiHub · ${stringResource(R.string.tool_ui_read_file, path)}"
        }
        if (server != AcpLocalBridge.SERVER_NAME) return null
        if (exposed.startsWith(AcpLocalBridge.NATIVE_PREFIX)) {
            val raw = exposed.removePrefix(AcpLocalBridge.NATIVE_PREFIX)
            val path = innerArgs?.text("path").orEmpty()
            return when {
                raw == "companion_request" -> stringResource(R.string.setting_page_tools_companion_request)
                raw == "memory_read" -> stringResource(R.string.cli_tool_rk_memory_read, path.ifBlank { "/" })
                raw in setOf("memory_write", "memory_str_replace", "memory_append") ->
                    stringResource(R.string.cli_tool_rk_memory_write, path.ifBlank { "/" })
                raw == "memory_delete" -> stringResource(R.string.cli_tool_rk_memory_delete, path.ifBlank { "/" })
                raw == "memory_list" -> stringResource(R.string.cli_tool_rk_memory_list)
                raw.startsWith("conversation_") -> stringResource(R.string.cli_tool_rk_conversation)
                raw.startsWith("qubagu_") -> stringResource(R.string.cli_tool_rk_qubagu)
                raw == "history_read" -> {
                    val from = (innerArgs?.get("fromIndex") as? JsonPrimitive)?.intOrNull
                    val to = (innerArgs?.get("toIndex") as? JsonPrimitive)?.intOrNull
                    val range = if (from != null && to != null) "#$from–#$to" else "..."
                    stringResource(R.string.cli_tool_rk_history_read, range)
                }
                raw == "use_skill" -> stringResource(R.string.cli_tool_rk_skill, innerArgs?.text("name").orEmpty())
                else -> stringResource(R.string.cli_tool_rk_generic, raw)
            }
        }
        if (exposed.startsWith(AcpLocalBridge.EXTERNAL_PREFIX)) {
            val clean = exposed.removePrefix(AcpLocalBridge.EXTERNAL_PREFIX).replace("__", " · ")
            return "MCP · $clean"
        }
        return null
    }

    /** A denied card's output is the denial itself, which the card already shows with its reason. */
    private fun outputText(context: ToolUIContext): String =
        if (context.tool.approvalState is ToolApprovalState.Denied) ""
        else context.tool.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }

    override fun hasSummary(context: ToolUIContext): Boolean =
        AcpParts.unifiedDiffOf(context.tool) != null || outputText(context).isNotBlank()

    @Composable
    override fun Summary(context: ToolUIContext) {
        val diff = remember(context) { AcpParts.unifiedDiffOf(context.tool) }
        if (diff != null) {
            DiffView(diff = diff, modifier = Modifier.fillMaxWidth(), maxLines = SUMMARY_MAX_LINES, showFileHeader = true)
            return
        }
        val text = outputText(context)
        if (text.isBlank()) return
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.small)
                .background(MaterialTheme.colorScheme.surfaceContainer)
                .padding(horizontal = 8.dp, vertical = 6.dp)
                .shimmer(isLoading = context.loading),
        ) {
            Text(
                text = text.lineSequence().take(SUMMARY_MAX_LINES).joinToString("\n"),
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                fontSize = 11.sp,
                lineHeight = 14.sp,
                maxLines = SUMMARY_MAX_LINES,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }

    @Composable
    override fun Preview(context: ToolUIContext, onDismissRequest: () -> Unit) {
        if (context.tool.toolName in setOf("acp_invoke_subagent", "acp_manage_subagents", "acp_send_message")) {
            Column(Modifier.fillMaxHeight(0.8f).padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(title(context), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.work_native_limits), style = MaterialTheme.typography.bodySmall)
                DefaultToolPreview(context = context)
            }
            return
        }
        val diff = remember(context) { AcpParts.unifiedDiffOf(context.tool) }
        val text = outputText(context)
        if (diff == null && text.isBlank()) {
            DefaultToolPreview(context = context)
            return
        }
        Column(
            modifier = Modifier
                .fillMaxHeight(0.8f)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(title(context), style = MaterialTheme.typography.titleMedium)
            if (diff != null) DiffView(diff = diff, modifier = Modifier.fillMaxWidth())
            if (text.isNotBlank()) {
                SelectionContainer {
                    Text(
                        text = text,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    )
                }
            }
        }
    }
}
