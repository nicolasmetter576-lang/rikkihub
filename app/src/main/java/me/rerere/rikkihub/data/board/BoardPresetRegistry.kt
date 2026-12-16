package me.rerere.rikkihub.data.board

import android.content.Context
import android.content.res.AssetManager
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.workspace.WorkspaceSafeDelete
import java.io.File
import java.util.Locale

/** Abstraction over APK assets (Android) and filesystem assets directory (JVM unit tests). */
interface BoardAssetSource {
    fun list(relativeDir: String): List<String>
    fun readText(relativePath: String): String?
}

class AndroidBoardAssetSource(private val assets: AssetManager) : BoardAssetSource {
    override fun list(relativeDir: String): List<String> =
        runCatching { assets.list(relativeDir)?.toList().orEmpty() }.getOrDefault(emptyList())

    override fun readText(relativePath: String): String? =
        runCatching { assets.open(relativePath).bufferedReader().use { it.readText() } }.getOrNull()
}

class FileBoardAssetSource(private val rootDir: File) : BoardAssetSource {
    override fun list(relativeDir: String): List<String> {
        val dir = File(rootDir, relativeDir)
        if (!dir.isDirectory) return emptyList()
        return dir.list()?.sorted().orEmpty()
    }

    override fun readText(relativePath: String): String? {
        val file = File(rootDir, relativePath)
        return if (file.isFile) runCatching { file.readText() }.getOrNull() else null
    }
}

data class RegisteredPreset(
    val spec: BoardPresetSpec,
    val origin: BoardAssetOrigin,
    val containsCustomScript: Boolean,
)

data class RegisteredSkin(
    val spec: BoardSkinSpec,
    val origin: BoardAssetOrigin,
)

data class RegisteredIconPack(
    val spec: BoardIconPackSpec,
    val origin: BoardAssetOrigin,
)

data class RegisteredBlueprint(
    val spec: BoardBlueprintSpec,
    val origin: BoardAssetOrigin,
    val containsCustomScript: Boolean,
    val chineseSpec: BoardBlueprintSpec? = null,
)

data class LocalizedLabel(
    val name: String,
    val description: String,
    val tags: List<String>,
)

/**
 * Immutable snapshot of all built-in and user-installed board presets, skins, icon packs, and blueprints.
 * Safe for lock-free O(1) reads on the Compose UI thread.
 */
data class BoardPresetCatalog(
    val loaded: Boolean = false,
    val revision: Int = 0,
    val presets: Map<String, RegisteredPreset> = emptyMap(),
    val skins: Map<String, RegisteredSkin> = emptyMap(),
    val iconPacks: Map<String, RegisteredIconPack> = emptyMap(),
    val blueprints: Map<String, RegisteredBlueprint> = emptyMap(),
    val presetAliases: Map<String, String> = emptyMap(),
    val skinAliases: Map<String, String> = emptyMap(),
    val blueprintAliases: Map<String, String> = emptyMap(),
    val availableIconIds: Map<String, Set<String>> = emptyMap(),
    /** Stripped, JS-safe runtime JSON for `window.rkBoardIcons.loadPacks(...)`. */
    val runtimeIconPacksJson: String = "{}",
) {
    fun resolvePreset(idOrAlias: String): RegisteredPreset? {
        val key = idOrAlias.trim()
        return presets[key] ?: presetAliases[key]?.let { presets[it] }
    }

    fun resolveSkin(idOrAlias: String): RegisteredSkin? {
        val key = idOrAlias.trim()
        return skins[key] ?: skinAliases[key]?.let { skins[it] }
    }

    fun resolveBlueprint(idOrAlias: String): RegisteredBlueprint? {
        val key = idOrAlias.trim()
        return blueprints[key] ?: blueprintAliases[key]?.let { blueprints[it] }
    }

    fun resolveIconPack(id: String): RegisteredIconPack? = iconPacks[id.trim()]

    companion object {
        fun localize(
            name: String,
            description: String,
            tags: List<String>,
            i18n: Map<String, BoardLocalizedMeta>,
            locale: Locale = Locale.getDefault(),
        ): LocalizedLabel {
            val lang = locale.language.lowercase()
            val entry = i18n[lang] ?: i18n["en"]
            return LocalizedLabel(
                name = entry?.name?.takeIf { it.isNotBlank() } ?: name,
                description = entry?.description?.takeIf { it.isNotBlank() } ?: description,
                tags = entry?.tags?.takeIf { it.isNotEmpty() } ?: tags,
            )
        }
    }
}

/**
 * Unified offline registry for board presets, skins, icon packs, and blueprints (zero DB migration).
 *
 * Reads built-in read-only resources from `assets/board/{presets,skins,icons,templates}` plus
 * [modules]' `presetAssetDirs`, and overlays user-imported resources from `filesDir/board/{presets,skins,icons,blueprints}`.
 * Built-in `core-map-v1` can never be overwritten by user imports.
 */
class BoardPresetRegistry(
    private val assetSource: BoardAssetSource,
    internal val userRoot: File,
    val modules: List<BoardExtensionModule> = BoardModules.BUILTIN,
) {
    constructor(
        context: Context,
        modules: List<BoardExtensionModule> = BoardModules.BUILTIN,
    ) : this(
        assetSource = AndroidBoardAssetSource(context.assets),
        userRoot = File(context.filesDir, "board"),
        modules = modules,
    )

    private val loadMutex = Mutex()
    private val _catalog = MutableStateFlow(BoardPresetCatalog())
    val catalog: StateFlow<BoardPresetCatalog> = _catalog.asStateFlow()

    val registeredModuleIds: Set<String> = modules.mapTo(linkedSetOf()) { it.id }

    suspend fun ensureLoaded(): BoardPresetCatalog {
        val cur = _catalog.value
        if (cur.loaded) return cur
        return loadMutex.withLock {
            val again = _catalog.value
            if (again.loaded) return@withLock again
            loadInternal(again.revision + 1)
        }
    }

    suspend fun reload(): BoardPresetCatalog = loadMutex.withLock {
        loadInternal(_catalog.value.revision + 1)
    }

    /** Deletes a user-installed asset (`preset`, `skin`, `icon-pack`, or `blueprint`) safely. */
    suspend fun deleteUserAsset(kind: String, id: String): Boolean {
        if (!BoardIdentifiers.isSafeAssetId(id)) return false
        val subDir = userSubDirForKind(kind) ?: return false
        val deleted = withContext(Dispatchers.IO) {
            val dir = File(userRoot, subDir)
            val target = File(dir, "$id.json")
            val dirCanon = dir.canonicalFile.toPath()
            val targetCanon = target.canonicalFile.toPath()
            if (!targetCanon.startsWith(dirCanon) || !target.exists()) return@withContext false
            WorkspaceSafeDelete.deleteTreeNoFollow(target)
            true
        }
        if (deleted) reload()
        return deleted
    }

    internal fun userDirFor(subDir: String): File = File(userRoot, subDir)

    internal fun userSubDirForKind(kind: String): String? = when (kind.lowercase()) {
        "preset" -> DIR_PRESETS
        "skin" -> DIR_SKINS
        "icon-pack" -> DIR_ICONS
        "blueprint" -> DIR_BLUEPRINTS
        else -> null
    }

    private suspend fun loadInternal(nextRevision: Int): BoardPresetCatalog = withContext(Dispatchers.IO) {
        val presets = linkedMapOf<String, RegisteredPreset>()
        val skins = linkedMapOf<String, RegisteredSkin>()
        val iconPacks = linkedMapOf<String, RegisteredIconPack>()
        val blueprints = linkedMapOf<String, RegisteredBlueprint>()

        // 1. Built-in assets
        loadBuiltinIconPacks(iconPacks)
        loadBuiltinSkins(skins)
        loadBuiltinPresets(presets)
        loadBuiltinLegacyTemplates(blueprints)

        // 2. User-installed assets (user wins on same ID, except reserved core-map-v1)
        loadUserIconPacks(iconPacks)
        loadUserSkins(skins)
        loadUserPresets(presets)
        loadUserBlueprints(blueprints)

        val presetAliases = linkedMapOf<String, String>()
        presets.values.forEach { reg ->
            reg.spec.aliases.forEach { alias -> if (alias !in presets) presetAliases[alias] = reg.spec.id }
        }
        val skinAliases = linkedMapOf<String, String>()
        skins.values.forEach { reg ->
            reg.spec.aliases.forEach { alias -> if (alias !in skins) skinAliases[alias] = reg.spec.id }
        }
        val blueprintAliases = linkedMapOf<String, String>()
        blueprints.values.forEach { reg ->
            reg.spec.aliases.forEach { alias -> if (alias !in blueprints) blueprintAliases[alias] = reg.spec.id }
        }

        val availableIconIds = iconPacks.mapValues { (_, reg) -> reg.spec.icons.keys.toSet() }
        val runtimeIconsJson = serializeRuntimeIconPacks(iconPacks.values.map { it.spec })

        val built = BoardPresetCatalog(
            loaded = true,
            revision = nextRevision,
            presets = presets,
            skins = skins,
            iconPacks = iconPacks,
            blueprints = blueprints,
            presetAliases = presetAliases,
            skinAliases = skinAliases,
            blueprintAliases = blueprintAliases,
            availableIconIds = availableIconIds,
            runtimeIconPacksJson = runtimeIconsJson,
        )
        _catalog.value = built
        built
    }

    private fun loadBuiltinIconPacks(out: MutableMap<String, RegisteredIconPack>) {
        val base = "board/icons"
        for (entry in assetSource.list(base)) {
            if (!entry.endsWith(".json")) continue
            val raw = assetSource.readText("$base/$entry") ?: continue
            parseIconPackFile(raw, allowReserved = true, origin = BoardAssetOrigin.BUILTIN)?.let { reg ->
                out[reg.spec.id] = reg
            }
        }
    }

    private fun loadBuiltinSkins(out: MutableMap<String, RegisteredSkin>) {
        val base = "board/skins"
        for (entry in assetSource.list(base)) {
            if (!entry.endsWith(".json")) continue
            val raw = assetSource.readText("$base/$entry") ?: continue
            parseSkinFile(raw, origin = BoardAssetOrigin.BUILTIN)?.let { reg ->
                out[reg.spec.id] = reg
            }
        }
    }

    private fun loadBuiltinPresets(out: MutableMap<String, RegisteredPreset>) {
        val dirs = linkedSetOf("board/presets")
        modules.forEach { mod ->
            mod.presetAssetDirs.forEach { rel -> dirs += "board/${rel.trimStart('/')}" }
        }
        for (root in dirs) {
            scanBuiltinPresetDir(root, out)
        }
    }

    private fun scanBuiltinPresetDir(dir: String, out: MutableMap<String, RegisteredPreset>) {
        for (entry in assetSource.list(dir)) {
            if (entry.endsWith(".json")) {
                val raw = assetSource.readText("$dir/$entry") ?: continue
                parsePresetFile(raw, origin = BoardAssetOrigin.BUILTIN).forEach { reg ->
                    out[reg.spec.id] = reg
                }
            } else {
                // Subdirectory: either category (`presets/dock/...`) or localized preset (`presets/dock/foo/{zh,en}.json`)
                val subPath = "$dir/$entry"
                val children = assetSource.list(subPath)
                val langJson = children.firstOrNull { it == "zh.json" || it == "en.json" }
                if (langJson != null && children.all { it.endsWith(".json") }) {
                    val raw = assetSource.readText("$subPath/$langJson") ?: continue
                    parsePresetFile(raw, origin = BoardAssetOrigin.BUILTIN).forEach { reg ->
                        out[reg.spec.id] = reg
                    }
                } else {
                    scanBuiltinPresetDir(subPath, out)
                }
            }
        }
    }

    private fun loadBuiltinLegacyTemplates(out: MutableMap<String, RegisteredBlueprint>) {
        val base = "board/templates"
        for (id in assetSource.list(base)) {
            if (id.endsWith(".json")) continue
            val zhRaw = assetSource.readText("$base/$id/zh.json")
            val enRaw = assetSource.readText("$base/$id/en.json")
            val primaryRaw = enRaw ?: zhRaw ?: continue
            runCatching {
                val primary = JsonInstant.parseToJsonElement(primaryRaw) as JsonObject
                val zhObj = zhRaw?.let { runCatching { JsonInstant.parseToJsonElement(it) as? JsonObject }.getOrNull() }
                val nameEn = (primary["name"] as? JsonPrimitive)?.content ?: id
                val descEn = (primary["description"] as? JsonPrimitive)?.content.orEmpty()
                val guide = (primary["guide"] as? JsonPrimitive)?.content.orEmpty()
                val ops = primary["ops"] as? JsonArray ?: JsonArray(emptyList())
                val i18n = buildMap {
                    put("en", BoardLocalizedMeta(name = nameEn, description = descEn))
                    if (zhObj != null) {
                        put(
                            "zh",
                            BoardLocalizedMeta(
                                name = (zhObj["name"] as? JsonPrimitive)?.content ?: nameEn,
                                description = (zhObj["description"] as? JsonPrimitive)?.content ?: descEn,
                            ),
                        )
                    }
                }
                val bp = BoardBlueprintSpec(
                    id = "blueprint.$id",
                    aliases = listOf(id),
                    name = nameEn,
                    description = descEn,
                    i18n = i18n,
                    guide = guide,
                    ops = ops,
                )
                val env = BoardPackEnvelope(id = bp.id, kind = "blueprint", name = bp.name, blueprints = listOf(bp))
                val hasScript = BoardPresetCompiler.scanScripts(env).isNotEmpty()
                val chinese = zhObj?.let {
                    bp.copy(
                        name = i18n.getValue("zh").name ?: bp.name,
                        description = i18n.getValue("zh").description ?: bp.description,
                        guide = (it["guide"] as? JsonPrimitive)?.content ?: guide,
                        ops = it["ops"] as? JsonArray ?: ops,
                    )
                }
                out[bp.id] = RegisteredBlueprint(bp, BoardAssetOrigin.BUILTIN, hasScript, chinese)
            }.onFailure { warn("bad built-in legacy template $id", it) }
        }
    }

    private fun loadUserIconPacks(out: MutableMap<String, RegisteredIconPack>) {
        val dir = File(userRoot, DIR_ICONS)
        if (!dir.isDirectory) return
        dir.listFiles { f -> f.isFile && f.extension == "json" }.orEmpty().sortedBy { it.name }.forEach { file ->
            runCatching {
                if (file.length() > BoardIconPackValidator.MAX_ICON_PACK_BYTES) return@forEach
                val raw = file.readText()
                BoardPackCodec.checkRawLimits(raw, BoardIconPackValidator.MAX_ICON_PACK_BYTES, BoardIconPackValidator.MAX_ICON_PACK_DEPTH)
                parseIconPackFile(raw, allowReserved = false, origin = BoardAssetOrigin.USER)?.let { reg ->
                    if (reg.spec.id != BoardIconPackValidator.RESERVED_BUILTIN_PACK) {
                        out[reg.spec.id] = reg
                    }
                }
            }.onFailure { warn("bad user icon pack ${file.name}", it) }
        }
    }

    private fun loadUserSkins(out: MutableMap<String, RegisteredSkin>) {
        val dir = File(userRoot, DIR_SKINS)
        if (!dir.isDirectory) return
        dir.listFiles { f -> f.isFile && f.extension == "json" }.orEmpty().sortedBy { it.name }.forEach { file ->
            runCatching {
                if (file.length() > BoardPackCodec.MAX_PACK_BYTES) return@forEach
                val raw = file.readText()
                BoardPackCodec.checkRawLimits(raw, BoardPackCodec.MAX_PACK_BYTES, BoardPackCodec.MAX_PACK_DEPTH)
                parseSkinFile(raw, origin = BoardAssetOrigin.USER)?.let { reg ->
                    out[reg.spec.id] = reg
                }
            }.onFailure { warn("bad user skin ${file.name}", it) }
        }
    }

    private fun loadUserPresets(out: MutableMap<String, RegisteredPreset>) {
        val dir = File(userRoot, DIR_PRESETS)
        if (!dir.isDirectory) return
        dir.listFiles { f -> f.isFile && f.extension == "json" }.orEmpty().sortedBy { it.name }.forEach { file ->
            runCatching {
                if (file.length() > BoardPackCodec.MAX_PACK_BYTES) return@forEach
                val raw = file.readText()
                BoardPackCodec.checkRawLimits(raw, BoardPackCodec.MAX_PACK_BYTES, BoardPackCodec.MAX_PACK_DEPTH)
                parsePresetFile(raw, origin = BoardAssetOrigin.USER).forEach { reg ->
                    out[reg.spec.id] = reg
                }
            }.onFailure { warn("bad user preset ${file.name}", it) }
        }
    }

    private fun loadUserBlueprints(out: MutableMap<String, RegisteredBlueprint>) {
        val dir = File(userRoot, DIR_BLUEPRINTS)
        if (!dir.isDirectory) return
        dir.listFiles { f -> f.isFile && f.extension == "json" }.orEmpty().sortedBy { it.name }.forEach { file ->
            runCatching {
                if (file.length() > BoardPackCodec.MAX_PACK_BYTES) return@forEach
                val raw = file.readText()
                BoardPackCodec.checkRawLimits(raw, BoardPackCodec.MAX_PACK_BYTES, BoardPackCodec.MAX_PACK_DEPTH)
                val bp = JsonInstant.decodeFromString(BoardBlueprintSpec.serializer(), raw)
                if (!BoardIdentifiers.isSafeAssetId(bp.id)) return@forEach
                val env = BoardPackEnvelope(id = bp.id, kind = "blueprint", name = bp.name, blueprints = listOf(bp))
                val hasScript = BoardPresetCompiler.scanScripts(env).isNotEmpty()
                out[bp.id] = RegisteredBlueprint(bp, BoardAssetOrigin.USER, hasScript)
            }.onFailure { warn("bad user blueprint ${file.name}", it) }
        }
    }

    private fun parseIconPackFile(raw: String, allowReserved: Boolean, origin: BoardAssetOrigin): RegisteredIconPack? =
        runCatching {
            val obj = JsonInstant.parseToJsonElement(raw) as JsonObject
            val pack = if ("iconPacks" in obj) {
                val env = JsonInstant.decodeFromString(BoardPackEnvelope.serializer(), raw)
                env.iconPacks.firstOrNull() ?: return null
            } else {
                JsonInstant.decodeFromString(BoardIconPackSpec.serializer(), raw)
            }
            val clean = BoardIconPackValidator.validateAndNormalize(pack, allowReservedBuiltin = allowReserved)
            RegisteredIconPack(clean, origin)
        }.onFailure { warn("bad icon pack", it) }.getOrNull()

    private fun parseSkinFile(raw: String, origin: BoardAssetOrigin): RegisteredSkin? =
        runCatching {
            val obj = JsonInstant.parseToJsonElement(raw) as JsonObject
            val skin = if ("skins" in obj) {
                val env = JsonInstant.decodeFromString(BoardPackEnvelope.serializer(), raw)
                env.skins.firstOrNull() ?: return null
            } else {
                JsonInstant.decodeFromString(BoardSkinSpec.serializer(), raw)
            }
            BoardSkinResolver.validateSkin(skin)
            RegisteredSkin(skin, origin)
        }.onFailure { warn("bad skin", it) }.getOrNull()

    private fun parsePresetFile(raw: String, origin: BoardAssetOrigin): List<RegisteredPreset> =
        runCatching {
            val obj = JsonInstant.parseToJsonElement(raw) as JsonObject
            val specs = if ("presets" in obj) {
                val env = JsonInstant.decodeFromString(BoardPackEnvelope.serializer(), raw)
                env.presets
            } else {
                listOf(JsonInstant.decodeFromString(BoardPresetSpec.serializer(), raw))
            }
            specs.mapNotNull { spec ->
                if (!BoardIdentifiers.isSafeAssetId(spec.id)) return@mapNotNull null
                BoardPresetCompiler.checkPresetUrls(spec)
                val hasScript = BoardPresetCompiler.presetContainsScript(spec)
                RegisteredPreset(spec, origin, hasScript)
            }
        }.onFailure { warn("bad preset", it) }.getOrDefault(emptyList())

    private fun serializeRuntimeIconPacks(packs: List<BoardIconPackSpec>): String {
        val root = buildJsonObject {
            for (pack in packs) {
                putJsonObject(pack.id) {
                    if (pack.name.isNotEmpty()) put("name", pack.name)
                    put("viewBox", pack.viewBox)
                    put("defaultStrokeWidth", pack.defaultStrokeWidth)
                    putJsonObject("icons") {
                        for ((iconId, icon) in pack.icons) {
                            putJsonObject(iconId) {
                                put("category", icon.category)
                                if (icon.labelZh.isNotEmpty()) put("labelZh", icon.labelZh)
                                if (icon.labelEn.isNotEmpty()) put("labelEn", icon.labelEn)
                                put("badge", icon.badge)
                                if (icon.color.isNotEmpty()) put("color", icon.color)
                                put("shapes", JsonArray(icon.shapes))
                            }
                        }
                    }
                }
            }
        }
        return JsonInstant.encodeToString(JsonObject.serializer(), root)
            .replace("\u2028", "\\u2028")
            .replace("\u2029", "\\u2029")
    }

    private fun warn(msg: String, t: Throwable) {
        runCatching { Log.w(TAG, msg, t) }
    }

    companion object {
        private const val TAG = "BoardPresetRegistry"
        internal const val DIR_PRESETS = "presets"
        internal const val DIR_SKINS = "skins"
        internal const val DIR_ICONS = "icons"
        internal const val DIR_BLUEPRINTS = "blueprints"
    }
}
