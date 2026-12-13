package me.rerere.rikkihub.data.board.modules

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.rikkihub.data.board.BoardDiagnostic
import me.rerere.rikkihub.data.board.BoardExtensionModule
import me.rerere.rikkihub.data.board.BoardValidationContext

/** Declarative detective clue corkboard component (`corkboard`) with draggable cards and catenary reasoning links. */
object CorkboardModule : BoardExtensionModule {
    override val id: String = "corkboard"
    override val componentTypes: Set<String> = setOf("corkboard")
    override val presetAssetDirs: List<String> = emptyList()

    private val VALID_LINK_TONES = setOf("red", "blue", "yellow")

    override fun validateNode(node: JsonObject, ctx: BoardValidationContext): List<BoardDiagnostic> {
        val type = (node["type"] as? JsonPrimitive)?.contentOrNull ?: return emptyList()
        if (type != "corkboard") return emptyList()

        val diagnostics = mutableListOf<BoardDiagnostic>()

        val hasNotesBind = (node["notesBind"] as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
            ?.isNotBlank() == true
        val hasNotes = node["notes"] is JsonArray
        if (!hasNotesBind && !hasNotes) {
            diagnostics += BoardDiagnostic(
                severity = BoardDiagnostic.Severity.WARNING,
                code = "MISSING_CORKBOARD_NOTES",
                message = "corkboard 需要提供 notesBind 路径或 notes 数组。",
                path = "notesBind",
            )
        }

        val linksArray = node["links"] as? JsonArray
        if (linksArray != null) {
            linksArray.forEachIndexed { index, element ->
                val linkObj = element as? JsonObject ?: return@forEachIndexed
                val toneEl = linkObj["tone"]?.takeUnless { it is JsonNull } ?: return@forEachIndexed
                val toneStr = (toneEl as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                val isTemplate = toneStr != null && (toneStr.contains("{{") || toneStr.contains("\${"))
                if (toneStr == null || (!isTemplate && toneStr.isNotEmpty() && toneStr.lowercase() !in VALID_LINK_TONES)) {
                    diagnostics += BoardDiagnostic(
                        severity = BoardDiagnostic.Severity.WARNING,
                        code = "CORKBOARD_INVALID_LINK_TONE",
                        message = "corkboard 连线 tone 仅支持 red、blue 或 yellow（当前值：${toneStr ?: toneEl}）。",
                        path = "links.$index.tone",
                    )
                }
            }
        }

        return diagnostics
    }
}
