package me.rerere.rikkihub.data.board.modules

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.rikkihub.data.board.BoardDiagnostic
import me.rerere.rikkihub.data.board.BoardExtensionModule
import me.rerere.rikkihub.data.board.BoardValidationContext

/** Declarative skeuomorphic prop & evidence showcase primitive (`artifact`). */
object ArtifactModule : BoardExtensionModule {
    override val id: String = "artifact"
    override val componentTypes: Set<String> = setOf("artifact")
    override val presetAssetDirs: List<String> = emptyList()

    private val VALID_VARIANTS: Set<String> = setOf(
        "ticket",
        "polaroid",
        "dossier",
        "clipping",
        "letter",
        "evidence_bag",
    )

    override fun validateNode(node: JsonObject, ctx: BoardValidationContext): List<BoardDiagnostic> {
        val type = (node["type"] as? JsonPrimitive)?.contentOrNull ?: return emptyList()
        if (type != "artifact") return emptyList()
        val out = mutableListOf<BoardDiagnostic>()

        val variantEl = node["variant"]
        if (variantEl != null && variantEl !is JsonNull) {
            val rawVariant = (variantEl as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
            if (rawVariant == null) {
                out += BoardDiagnostic(
                    severity = BoardDiagnostic.Severity.WARNING,
                    code = "INVALID_ARTIFACT_VARIANT",
                    message = "artifact 的 variant 必须是字符串（可选：ticket / polaroid / dossier / clipping / letter / evidence_bag）。",
                    path = "variant",
                )
            } else if (
                rawVariant.isNotEmpty() &&
                !rawVariant.contains("{{") &&
                !rawVariant.contains("\${") &&
                rawVariant.lowercase() !in VALID_VARIANTS
            ) {
                out += BoardDiagnostic(
                    severity = BoardDiagnostic.Severity.WARNING,
                    code = "INVALID_ARTIFACT_VARIANT",
                    message = "artifact 不支持 variant=\"$rawVariant\"（可选：ticket / polaroid / dossier / clipping / letter / evidence_bag）。",
                    path = "variant",
                )
            }
        }

        val redactedEl = node["redacted"]
        if (redactedEl != null && redactedEl !is JsonNull) {
            out += BoardDiagnostic(
                severity = BoardDiagnostic.Severity.WARNING,
                code = "DEPRECATED_ARTIFACT_REDACTED",
                message = "artifact 已废止未过滤的 redacted 字段以防剧透泄漏（P0-1）。请改将机密内容写入 state 条目的 hidden 字段并配合 redactedMask: true，剧情揭晓后再迁入 declassified 或 body。",
                path = "redacted",
            )
        }

        val rawImage = (node["image"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
        if (rawImage.isNotEmpty() && !rawImage.contains("{{") && !rawImage.contains("\${") && rawImage.startsWith("asset:")) {
            val assetName = rawImage.removePrefix("asset:")
            if (assetName !in ctx.availableAssets) {
                out += BoardDiagnostic(
                    severity = BoardDiagnostic.Severity.WARNING,
                    code = "MISSING_ASSET",
                    message = "artifact 引用的 \"$rawImage\" 不在这块看板已上传的图片里。请调用 board_asset_list 核对真实图片名。",
                    path = "image",
                )
            }
        }
        return out
    }
}
