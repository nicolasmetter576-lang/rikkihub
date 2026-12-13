package me.rerere.rikkihub.data.board.modules

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import me.rerere.rikkihub.data.board.BoardDiagnostic
import me.rerere.rikkihub.data.board.BoardExtensionModule
import me.rerere.rikkihub.data.board.BoardValidationContext

/** Declarative relationship network graph component (`graph`) with ring and faction layouts. */
object GraphModule : BoardExtensionModule {
    override val id: String = "graph"
    override val componentTypes: Set<String> = setOf("graph")
    override val presetAssetDirs: List<String> = emptyList()

    private val VALID_LAYOUTS = setOf("ring", "faction")
    private const val MIN_NODES = 2
    private const val MAX_NODES = 18

    override fun validateNode(node: JsonObject, ctx: BoardValidationContext): List<BoardDiagnostic> {
        val type = (node["type"] as? JsonPrimitive)?.contentOrNull ?: return emptyList()
        if (type != "graph") return emptyList()

        val diags = mutableListOf<BoardDiagnostic>()

        val layoutEl = node["layout"]
        if (layoutEl != null && layoutEl !is JsonNull) {
            val layoutStr = (layoutEl as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
            val isTemplate = layoutStr != null && (layoutStr.contains("{{") || layoutStr.contains("\${"))
            if (layoutStr == null || (!isTemplate && layoutStr.isNotEmpty() && layoutStr !in VALID_LAYOUTS)) {
                diags += BoardDiagnostic(
                    severity = BoardDiagnostic.Severity.WARNING,
                    code = "GRAPH_INVALID_LAYOUT",
                    message = "graph 的 layout 仅支持 \"ring\" 或 \"faction\"（当前值：${layoutStr ?: layoutEl}）。",
                    path = "layout",
                )
            }
        }

        val maxNodesEl = node["maxNodes"]
        if (maxNodesEl != null && maxNodesEl !is JsonNull) {
            val prim = maxNodesEl as? JsonPrimitive
            val rawStr = prim?.takeIf { it.isString }?.content?.trim()
            val isTemplate = rawStr != null && (rawStr.contains("{{") || rawStr.contains("\${"))
            if (!isTemplate) {
                val parsed = prim?.intOrNull
                    ?: prim?.doubleOrNull?.takeIf { it.isFinite() && it == kotlin.math.floor(it) }?.toInt()
                    ?: rawStr?.toIntOrNull()
                if (parsed == null || parsed !in MIN_NODES..MAX_NODES) {
                    diags += BoardDiagnostic(
                        severity = BoardDiagnostic.Severity.WARNING,
                        code = "GRAPH_INVALID_MAX_NODES",
                        message = "graph 的 maxNodes 应为 $MIN_NODES..$MAX_NODES 之间的整数（当前值：$maxNodesEl）。",
                        path = "maxNodes",
                    )
                }
            }
        }

        return diags
    }
}
