package me.rerere.rikkihub.data.board.modules

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.rikkihub.data.board.BoardDiagnostic
import me.rerere.rikkihub.data.board.BoardExtensionModule
import me.rerere.rikkihub.data.board.BoardValidationContext

/** Built-in declarative status primitives: discrete slot trackers (`clock` is owned by [ClockModule]). */
object BuiltinStatusModule : BoardExtensionModule {
    override val id: String = "builtin.status"
    override val componentTypes: Set<String> = setOf("slots")
}

/** Built-in declarative card primitives: KPI stats, checkable items, anti-spoiler secret boxes, and collapsible blocks. */
object BuiltinCardModule : BoardExtensionModule {
    override val id: String = "builtin.card"
    override val componentTypes: Set<String> = setOf("stat", "check_item", "secret_box", "collapse")
}

/** Built-in declarative image container primitive (`media_frame`) with asset existence micro-diagnostics. */
object BuiltinImageModule : BoardExtensionModule {
    override val id: String = "builtin.image"
    override val componentTypes: Set<String> = setOf("media_frame")

    override fun validateNode(node: JsonObject, ctx: BoardValidationContext): List<BoardDiagnostic> {
        val type = (node["type"] as? JsonPrimitive)?.contentOrNull ?: return emptyList()
        if (type != "media_frame") return emptyList()
        val src = (node["src"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
        if (src.isEmpty() || src.contains("{{")) return emptyList()
        if (src.startsWith("asset:")) {
            val assetName = src.removePrefix("asset:")
            if (assetName !in ctx.availableAssets) {
                return listOf(
                    BoardDiagnostic(
                        severity = BoardDiagnostic.Severity.WARNING,
                        code = "MISSING_ASSET",
                        message = "media_frame 引用的 \"$src\" 不在这块看板已上传的图片里。请调用 board_asset_list 核对真实图片名，或改用 image.pending_slot。",
                        path = "src",
                    )
                )
            }
        }
        return emptyList()
    }
}
