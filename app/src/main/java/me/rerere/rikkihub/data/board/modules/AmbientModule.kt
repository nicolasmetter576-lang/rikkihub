package me.rerere.rikkihub.data.board.modules

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import me.rerere.rikkihub.data.board.BoardDiagnostic
import me.rerere.rikkihub.data.board.BoardExtensionModule
import me.rerere.rikkihub.data.board.BoardSafeCss
import me.rerere.rikkihub.data.board.BoardValidationContext

/** Declarative lightweight ambient atmosphere layer (`rain`, `snow`, `embers`, `scanline`, `dust`, `vignette`, `none`). */
object AmbientModule : BoardExtensionModule {
    override val id: String = "ambient"
    override val componentTypes: Set<String> = setOf("ambient")
    override val presetAssetDirs: List<String> = emptyList()

    val SUPPORTED_EFFECTS: Set<String> = setOf(
        "rain",
        "snow",
        "embers",
        "scanline",
        "dust",
        "vignette",
        "none",
    )

    private fun isPlaceholder(raw: String): Boolean =
        raw.contains("{{") || raw.contains("\${")

    override fun validateNode(node: JsonObject, ctx: BoardValidationContext): List<BoardDiagnostic> {
        val type = (node["type"] as? JsonPrimitive)?.contentOrNull ?: return emptyList()
        if (type != "ambient") return emptyList()

        val diagnostics = mutableListOf<BoardDiagnostic>()

        val effectEl = node["effect"]
        if (effectEl != null && effectEl !is JsonNull) {
            val effectRaw = (effectEl as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
            if (effectRaw == null) {
                diagnostics += BoardDiagnostic(
                    severity = BoardDiagnostic.Severity.WARNING,
                    code = "UNSUPPORTED_AMBIENT_EFFECT",
                    message = "ambient 的 effect 必须是字符串（支持：rain、snow、embers、scanline、dust、vignette、none）。",
                    path = "effect",
                )
            } else if (effectRaw.isEmpty() || (!isPlaceholder(effectRaw) && effectRaw.lowercase() !in SUPPORTED_EFFECTS)) {
                diagnostics += BoardDiagnostic(
                    severity = BoardDiagnostic.Severity.WARNING,
                    code = "UNSUPPORTED_AMBIENT_EFFECT",
                    message = "ambient 不支持效果 \"$effectRaw\"（支持：rain、snow、embers、scanline、dust、vignette、none）。",
                    path = "effect",
                )
            }
        }

        val intensityEl = node["intensity"]
        if (intensityEl != null && intensityEl !is JsonNull) {
            val prim = intensityEl as? JsonPrimitive
            val rawStr = prim?.takeIf { it.isString }?.content?.trim()
            if (rawStr == null || !isPlaceholder(rawStr)) {
                val value = prim?.doubleOrNull
                if (value == null || !value.isFinite() || value < 0.0 || value > 1.0) {
                    diagnostics += BoardDiagnostic(
                        severity = BoardDiagnostic.Severity.WARNING,
                        code = "INVALID_AMBIENT_INTENSITY",
                        message = "ambient 的 intensity 必须在 0.0 到 1.0 之间。",
                        path = "intensity",
                    )
                }
            }
        }

        val colorPrim = node["color"] as? JsonPrimitive
        val colorRaw = colorPrim?.takeIf { it.isString }?.content?.trim()
        if (!colorRaw.isNullOrEmpty() && !isPlaceholder(colorRaw) && BoardSafeCss.sanitizeValue(colorRaw) == null) {
            diagnostics += BoardDiagnostic(
                severity = BoardDiagnostic.Severity.WARNING,
                code = "UNSAFE_AMBIENT_COLOR",
                message = "ambient 的 color \"$colorRaw\" 未通过安全 CSS 校验。",
                path = "color",
            )
        }

        return diagnostics
    }
}
