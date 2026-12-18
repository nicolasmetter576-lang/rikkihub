package me.rerere.rikkihub.data.board

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Localized display override for a preset, skin, blueprint, or pack. A preset's [strings] fill the `${t.<key>}`
 * texts of its templates and param defaults (see [BoardPresetCompiler.localize]).
 */
@Serializable
data class BoardLocalizedMeta(
    val name: String? = null,
    val description: String? = null,
    val tags: List<String>? = null,
    val strings: Map<String, String> = emptyMap(),
)

@Serializable
data class BoardPackRequires(
    val minRuntimeVersion: Int = 1,
    val iconPacks: List<String> = emptyList(),
    val modules: List<String> = emptyList(),
)

@Serializable
data class BoardSecurityMeta(
    val containsCustomScript: Boolean = false,
)

@Serializable
data class BoardPresetParamSpec(
    val type: String = "string",
    val required: Boolean = false,
    val default: JsonElement? = null,
    val desc: String = "",
    val min: Double? = null,
    val max: Double? = null,
    val maxLength: Int? = null,
    val maxItems: Int? = null,
    val enum: List<JsonElement> = emptyList(),
    val pattern: String? = null,
)

@Serializable
data class BoardPresetPanelDefaults(
    val type: String = "component",
    val pinned: Boolean = false,
    val collapsed: Boolean = false,
    val background: Boolean = false,
    val bare: Boolean = false,
    val dockOnly: Boolean = false,
    val tray: Boolean = false,
)

@Serializable
data class BoardPresetSpec(
    val id: String,
    val aliases: List<String> = emptyList(),
    val category: String,
    val name: String,
    val description: String = "",
    val tags: List<String> = emptyList(),
    val i18n: Map<String, BoardLocalizedMeta> = emptyMap(),
    val security: BoardSecurityMeta = BoardSecurityMeta(),
    val requires: BoardPackRequires = BoardPackRequires(),
    val themeDefaults: JsonObject = JsonObject(emptyMap()),
    val params: Map<String, BoardPresetParamSpec> = emptyMap(),
    val agentGuide: String = "",
    val panelDefaults: BoardPresetPanelDefaults = BoardPresetPanelDefaults(),
    val template: JsonElement? = null,
    val dockFallback: JsonElement? = null,
    /** Optional HTML template for external FREE script presets. */
    val htmlTemplate: String? = null,
    /** Optional dock HTML template for external FREE script presets. */
    val dockHtmlTemplate: String? = null,
)

@Serializable
data class BoardSkinModes(
    val light: Map<String, String> = emptyMap(),
    val dark: Map<String, String> = emptyMap(),
    val amoled: Map<String, String> = emptyMap(),
)

@Serializable
data class BoardSkinSpec(
    val id: String,
    val aliases: List<String> = emptyList(),
    val name: String,
    val description: String = "",
    val tags: List<String> = emptyList(),
    val i18n: Map<String, BoardLocalizedMeta> = emptyMap(),
    val inheritHostColors: Boolean = false,
    val recommendedDockStyle: String = "card",
    val shared: Map<String, String> = emptyMap(),
    val modes: BoardSkinModes = BoardSkinModes(),
    val amoledStrongOverrides: Map<String, String> = emptyMap(),
)

@Serializable
data class BoardIconSpec(
    val category: String = "signal",
    val labelZh: String = "",
    val labelEn: String = "",
    val badge: String = "circle",
    val color: String = "",
    val shapes: List<JsonObject> = emptyList(),
    /** Optional raw SVG input accepted only during import, normalized into [shapes] before storage. */
    val svg: String? = null,
)

@Serializable
data class BoardIconPackSpec(
    val id: String,
    val name: String,
    val description: String = "",
    val i18n: Map<String, BoardLocalizedMeta> = emptyMap(),
    val viewBox: String = "0 0 24 24",
    val defaultStrokeWidth: Double = 1.75,
    val icons: Map<String, BoardIconSpec> = emptyMap(),
)

@Serializable
data class BoardBlueprintSpec(
    val id: String,
    val aliases: List<String> = emptyList(),
    val name: String,
    val description: String = "",
    val tags: List<String> = emptyList(),
    val i18n: Map<String, BoardLocalizedMeta> = emptyMap(),
    val guide: String = "",
    val ops: JsonArray = JsonArray(emptyList()),
    val assets: Map<String, String> = emptyMap(),
)

@Serializable
data class BoardPackEnvelope(
    val format: String = PACK_FORMAT,
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val id: String,
    val kind: String = "pack",
    val name: String,
    val version: String = "1.0.0",
    val author: String = "",
    val description: String = "",
    val tags: List<String> = emptyList(),
    val locale: String = "en",
    val requires: BoardPackRequires = BoardPackRequires(),
    val security: BoardSecurityMeta = BoardSecurityMeta(),
    val skins: List<BoardSkinSpec> = emptyList(),
    val iconPacks: List<BoardIconPackSpec> = emptyList(),
    val presets: List<BoardPresetSpec> = emptyList(),
    val blueprints: List<BoardBlueprintSpec> = emptyList(),
    val assets: Map<String, String> = emptyMap(),
) {
    companion object {
        const val PACK_FORMAT = "rikkihub.board.pack"
        const val CURRENT_SCHEMA_VERSION = 1
        const val CURRENT_RUNTIME_VERSION = 4
        val VALID_KINDS: Set<String> = setOf("pack", "preset", "skin", "icon-pack", "blueprint", "map")
    }
}

enum class BoardAssetOrigin { BUILTIN, USER }

enum class PackConflictStrategy { OVERWRITE, KEEP_COPY, SKIP }

data class PackScriptPreview(
    val itemKind: String,
    val itemId: String,
    val title: String,
    val source: String,
)

data class PackConflictItem(
    val kind: String,
    val id: String,
    val existingOrigin: BoardAssetOrigin,
)

data class PackInspectResult(
    val envelope: BoardPackEnvelope,
    val containsCustomScript: Boolean,
    val scriptPreviews: List<PackScriptPreview>,
    val conflicts: List<PackConflictItem>,
    val presetCount: Int,
    val skinCount: Int,
    val iconPackCount: Int,
    val blueprintCount: Int,
    val assetCount: Int,
)

data class PackImportReport(
    val importedPresets: Int,
    val importedSkins: Int,
    val importedIconPacks: Int,
    val importedBlueprints: Int,
    val skippedCount: Int,
    val renamedIds: Map<String, String>,
)

class BoardPackException(message: String) : Exception(message)

object BoardIdentifiers {
    val ASSET_ID = Regex("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$")
    val ENTITY_ID = Regex("^[a-zA-Z0-9_.:-]{1,64}$")
    val ICON_PACK_ID = Regex("^[a-z0-9][a-z0-9_-]{1,39}$")
    val ICON_ID = Regex("^[a-z0-9][a-z0-9_-]{0,39}$")
    val RESERVED_JS_KEYS: Set<String> = setOf("__proto__", "constructor", "prototype")

    fun isWebImage(src: String): Boolean =
        (src.startsWith("https://", true) || src.startsWith("http://", true)) && src.toHttpUrlOrNull() != null

    fun isSafeAssetId(id: String): Boolean =
        ASSET_ID.matches(id) &&
            !id.contains("..") &&
            id !in RESERVED_JS_KEYS

    fun isSafeEntityId(id: String): Boolean =
        ENTITY_ID.matches(id) &&
            id !in RESERVED_JS_KEYS &&
            id.split('.', ':').none { it in RESERVED_JS_KEYS }
}
