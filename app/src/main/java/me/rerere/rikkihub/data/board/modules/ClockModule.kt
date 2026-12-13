package me.rerere.rikkihub.data.board.modules

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import me.rerere.rikkihub.data.board.BoardDiagnostic
import me.rerere.rikkihub.data.board.BoardExtensionModule
import me.rerere.rikkihub.data.board.BoardValidationContext

/** Declarative interactive segmented progress clock module (`clock`). */
object ClockModule : BoardExtensionModule {
    override val id: String = "clock"
    override val componentTypes: Set<String> = setOf("clock")
    override val presetAssetDirs: List<String> = emptyList()

    private val VALID_SEGMENTS: Set<Int> = setOf(4, 6, 8, 12)

    override fun validateNode(node: JsonObject, ctx: BoardValidationContext): List<BoardDiagnostic> {
        val type = (node["type"] as? JsonPrimitive)?.contentOrNull ?: return emptyList()
        if (type != "clock") return emptyList()
        val out = mutableListOf<BoardDiagnostic>()

        val segmentsEl = node["segments"]
        if (segmentsEl != null && segmentsEl !is JsonNull) {
            val prim = segmentsEl as? JsonPrimitive
            if (prim == null) {
                out += BoardDiagnostic(
                    severity = BoardDiagnostic.Severity.WARNING,
                    code = "INVALID_CLOCK_SEGMENTS",
                    message = "clock 的 segments 必须为 4、6、8 或 12。",
                    path = "segments",
                )
            } else {
                val raw = prim.contentOrNull?.trim().orEmpty()
                val isPlaceholder = prim.isString && (raw.contains("{{") || raw.contains("\${"))
                if (!isPlaceholder) {
                    val segInt = prim.intOrNull ?: raw.toIntOrNull()
                    if (segInt == null || segInt !in VALID_SEGMENTS) {
                        out += BoardDiagnostic(
                            severity = BoardDiagnostic.Severity.WARNING,
                            code = "INVALID_CLOCK_SEGMENTS",
                            message = "clock 不支持 segments=$raw（可选：4 / 6 / 8 / 12）。",
                            path = "segments",
                        )
                    }
                }
            }
        }

        val interactive = (node["interactive"] as? JsonPrimitive)?.booleanOrNull == true
        if (interactive) {
            val bind = (node["bind"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
            if (bind.isEmpty()) {
                out += BoardDiagnostic(
                    severity = BoardDiagnostic.Severity.WARNING,
                    code = "CLOCK_INTERACTIVE_WITHOUT_BIND",
                    message = "clock 开启 interactive=true 时必须提供 bind，以便点击扇瓣或按钮写回 state。",
                    path = "bind",
                )
            }
        }

        return out
    }
}
