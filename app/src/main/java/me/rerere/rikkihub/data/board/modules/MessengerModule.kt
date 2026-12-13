package me.rerere.rikkihub.data.board.modules

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.rikkihub.data.board.BoardDiagnostic
import me.rerere.rikkihub.data.board.BoardExtensionModule
import me.rerere.rikkihub.data.board.BoardValidationContext

/** Declarative multi-channel communicator module (`messenger`) supporting chat, terminal, and radio styles. */
object MessengerModule : BoardExtensionModule {
    override val id: String = "messenger"
    override val componentTypes: Set<String> = setOf("messenger")
    override val presetAssetDirs: List<String> = emptyList()

    private val VALID_STYLES: Set<String> = setOf("chat", "terminal", "radio")

    override fun validateNode(node: JsonObject, ctx: BoardValidationContext): List<BoardDiagnostic> {
        val type = (node["type"] as? JsonPrimitive)?.contentOrNull ?: return emptyList()
        if (type != "messenger") return emptyList()

        val diags = mutableListOf<BoardDiagnostic>()
        for (field in listOf("variant", "style")) {
            val el = node[field] ?: continue
            if (el is JsonNull) continue
            val value = (el as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
            if (value != null && (value.isEmpty() || value.contains("{{") || value.contains("\${"))) continue
            if (value == null || value.lowercase() !in VALID_STYLES) {
                diags += BoardDiagnostic(
                    severity = BoardDiagnostic.Severity.WARNING,
                    code = "INVALID_MESSENGER_STYLE",
                    message = "messenger 节点的 $field 仅支持 chat / terminal / radio（当前为 \"${value ?: el}\"），渲染时将回退为 chat。",
                    path = field,
                )
            }
        }
        return diags
    }
}
