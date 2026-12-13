package me.rerere.rikkihub.data.board.modules

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import me.rerere.rikkihub.data.board.BoardDiagnostic
import me.rerere.rikkihub.data.board.BoardExtensionModule
import me.rerere.rikkihub.data.board.BoardValidationContext

/** Declarative tabletop primitives: multi-axis stat radar, turn initiative strip, and frozen dice roll log. */
object TabletopModule : BoardExtensionModule {
    override val id: String = "tabletop"
    override val componentTypes: Set<String> = setOf("radar", "initiative", "dice_log")
    override val presetAssetDirs: List<String> = emptyList()

    private const val MIN_RADAR_AXES = 3
    private const val MAX_RADAR_AXES = 8
    private val DICE_SOURCES = setOf("conversation", "state", "both")

    override fun validateNode(node: JsonObject, ctx: BoardValidationContext): List<BoardDiagnostic> {
        val type = (node["type"] as? JsonPrimitive)?.contentOrNull ?: return emptyList()
        return when (type) {
            "radar" -> validateRadar(node)
            "initiative" -> validateInitiative(node)
            "dice_log" -> validateDiceLog(node)
            else -> emptyList()
        }
    }

    private fun validateRadar(node: JsonObject): List<BoardDiagnostic> {
        val diagnostics = mutableListOf<BoardDiagnostic>()
        val axesEl = node["axes"]
        if (axesEl is JsonArray && (axesEl.size < MIN_RADAR_AXES || axesEl.size > MAX_RADAR_AXES)) {
            diagnostics += BoardDiagnostic(
                severity = BoardDiagnostic.Severity.WARNING,
                code = "INVALID_RADAR_AXES",
                message = "radar 的 axes 数量应在 $MIN_RADAR_AXES 到 $MAX_RADAR_AXES 之间（当前 ${axesEl.size} 项）。",
                path = "axes",
            )
        }
        val maxEl = node["max"]
        if (maxEl != null && maxEl !is JsonNull) {
            val prim = maxEl as? JsonPrimitive
            if (!(prim != null && prim.isString && prim.content.contains("{{"))) {
                val maxVal = prim?.doubleOrNull
                if (maxVal == null || !maxVal.isFinite() || maxVal <= 0.0) {
                    diagnostics += BoardDiagnostic(
                        severity = BoardDiagnostic.Severity.WARNING,
                        code = "INVALID_RADAR_MAX",
                        message = "radar 的 max 必须是大于 0 的数值。",
                        path = "max",
                    )
                }
            }
        }
        return diagnostics
    }

    private fun validateInitiative(node: JsonObject): List<BoardDiagnostic> {
        val hasBind = (node["entriesBind"] as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
            ?.isNotBlank() == true
        val hasEntries = node["entries"] is JsonArray
        if (!hasBind && !hasEntries) {
            return listOf(
                BoardDiagnostic(
                    severity = BoardDiagnostic.Severity.WARNING,
                    code = "MISSING_INITIATIVE_ENTRIES",
                    message = "initiative 需要提供 entriesBind 路径或 entries 数组。",
                    path = "entriesBind",
                )
            )
        }
        return emptyList()
    }

    private fun validateDiceLog(node: JsonObject): List<BoardDiagnostic> {
        val diagnostics = mutableListOf<BoardDiagnostic>()
        val limitEl = node["limit"]
        if (limitEl != null && limitEl !is JsonNull) {
            val prim = limitEl as? JsonPrimitive
            if (!(prim != null && prim.isString && prim.content.contains("{{"))) {
                val limitVal = prim?.doubleOrNull
                if (limitVal == null || !limitVal.isFinite() || limitVal < 1.0) {
                    diagnostics += BoardDiagnostic(
                        severity = BoardDiagnostic.Severity.WARNING,
                        code = "INVALID_DICE_LOG_LIMIT",
                        message = "dice_log 的 limit 必须是大于等于 1 的数字。",
                        path = "limit",
                    )
                }
            }
        }
        val sourceEl = node["source"] as? JsonPrimitive
        if (sourceEl != null && sourceEl.isString) {
            val src = sourceEl.content.trim()
            if (src.isNotEmpty() && !src.contains("{{") && src.lowercase() !in DICE_SOURCES) {
                diagnostics += BoardDiagnostic(
                    severity = BoardDiagnostic.Severity.WARNING,
                    code = "INVALID_DICE_LOG_SOURCE",
                    message = "dice_log 的 source 仅支持 conversation、state 或 both。",
                    path = "source",
                )
            }
        }
        return diagnostics
    }
}
