package me.rerere.rikkihub.data.board

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkihub.data.board.BoardMap.str
import me.rerere.rikkihub.utils.JsonInstant
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64
import kotlin.uuid.Uuid

/**
 * `.rkboard.json` pack validator, custom script scanner, atomic importer, and exporter.
 */
class BoardPackCodec(private val registry: BoardPresetRegistry) {
    /**
     * Step 1–4 preflight inspection without writing anything to disk.
     * Enforces size & nesting depth limits, schema & runtime version checks, CSS/SVG/URL whitelists,
     * and unconditional custom script scanning.
     */
    suspend fun inspect(raw: String): PackInspectResult {
        val catalog = registry.ensureLoaded()
        return inspectAgainst(raw, catalog)
    }

    fun inspectAgainst(raw: String, catalog: BoardPresetCatalog): PackInspectResult {
        checkRawLimits(raw, MAX_PACK_BYTES, MAX_PACK_DEPTH)
        val envelope = try {
            JsonInstant.decodeFromString(BoardPackEnvelope.serializer(), raw)
        } catch (e: Exception) {
            throw BoardPackException("invalid .rkboard.json: ${e.message}")
        }
        if (envelope.format != BoardPackEnvelope.PACK_FORMAT) {
            throw BoardPackException("unsupported format \"${envelope.format}\" (expected \"${BoardPackEnvelope.PACK_FORMAT}\")")
        }
        if (envelope.schemaVersion != BoardPackEnvelope.CURRENT_SCHEMA_VERSION) {
            throw BoardPackException("unsupported schemaVersion ${envelope.schemaVersion}")
        }
        if (envelope.kind !in BoardPackEnvelope.VALID_KINDS) {
            throw BoardPackException("unknown pack kind \"${envelope.kind}\"")
        }
        if (envelope.requires.minRuntimeVersion > BoardPackEnvelope.CURRENT_RUNTIME_VERSION) {
            throw BoardPackException(
                "pack requires runtime v${envelope.requires.minRuntimeVersion}, current app supports v${BoardPackEnvelope.CURRENT_RUNTIME_VERSION}"
            )
        }
        if (!BoardIdentifiers.isSafeAssetId(envelope.id)) {
            throw BoardPackException("invalid pack id \"${envelope.id}\"")
        }
        if (envelope.name.isBlank()) {
            throw BoardPackException("pack is missing name")
        }
        if (envelope.kind == "icon-pack") {
            checkRawLimits(raw, BoardIconPackValidator.MAX_ICON_PACK_BYTES, BoardIconPackValidator.MAX_ICON_PACK_DEPTH)
        }

        val normalizedIconPacks = envelope.iconPacks.map { pack ->
            val packJson = JsonInstant.encodeToString(BoardIconPackSpec.serializer(), pack)
            checkRawLimits(packJson, BoardIconPackValidator.MAX_ICON_PACK_BYTES, BoardIconPackValidator.MAX_ICON_PACK_DEPTH)
            BoardIconPackValidator.validateAndNormalize(pack, allowReservedBuiltin = false)
        }

        envelope.skins.forEach { skin -> BoardSkinResolver.validateSkin(skin) }

        envelope.presets.forEach { preset ->
            if (!BoardIdentifiers.isSafeAssetId(preset.id)) {
                throw BoardPackException("invalid preset id \"${preset.id}\"")
            }
            if (preset.category.lowercase() !in VALID_PRESET_CATEGORIES) {
                throw BoardPackException("preset \"${preset.id}\" has invalid category \"${preset.category}\"")
            }
            if (preset.name.isBlank()) {
                throw BoardPackException("preset \"${preset.id}\" is missing name")
            }
            preset.params.forEach { (paramName, paramSpec) ->
                if (paramSpec.type.lowercase() !in BoardPresetCompiler.VALID_PARAM_TYPES) {
                    throw BoardPackException("preset \"${preset.id}\" param \"$paramName\" has unsupported type \"${paramSpec.type}\"")
                }
                paramSpec.pattern?.let { pat ->
                    try {
                        Regex(pat)
                    } catch (e: Exception) {
                        throw BoardPackException("preset \"${preset.id}\" param \"$paramName\" has invalid regex pattern: ${e.message}")
                    }
                }
            }
            BoardPresetCompiler.checkPresetUrls(preset)
        }

        envelope.blueprints.forEach { bp ->
            if (!BoardIdentifiers.isSafeAssetId(bp.id)) {
                throw BoardPackException("invalid blueprint id \"${bp.id}\"")
            }
            if (bp.name.isBlank()) {
                throw BoardPackException("blueprint \"${bp.id}\" is missing name")
            }
            val parsedOps = try {
                BoardOp.parseList(bp.ops)
            } catch (e: BoardOpException) {
                throw BoardPackException("blueprint \"${bp.id}\" has invalid ops: ${e.message}")
            }
            BoardPresetCompiler.checkNoExternalUrls(bp.ops, "${bp.id}.ops")
            parsedOps.forEach { op ->
                val bodies = when (op) {
                    is BoardOp.PanelAdd -> if (op.type == BoardPanelType.COMPONENT) listOfNotNull(op.content, op.dock) else emptyList()
                    is BoardOp.PanelSet -> if (op.type != BoardPanelType.FREE) listOfNotNull(op.content, op.dock) else emptyList()
                    else -> emptyList()
                }
                bodies.forEach { body ->
                    val t = body.trim()
                    if (t.startsWith("{") || t.startsWith("[")) {
                        checkRawLimits(t, BoardLimits.PANEL_BYTES, MAX_PACK_DEPTH)
                        runCatching { JsonInstant.parseToJsonElement(t) }.getOrNull()?.let { el ->
                            BoardPresetCompiler.checkNoExternalUrls(el, "${bp.id}.ops")
                        }
                    }
                }
            }
            if (bp.assets.isNotEmpty()) {
                for ((name, uri) in envelope.assets) {
                    val existing = bp.assets[name] ?: continue
                    if (existing.trim() != uri.trim()) throw BoardPackException("Conflicting embedded asset: $name")
                }
                validateEmbeddedAssets(bp.assets + envelope.assets)
            }
        }

        validateEmbeddedAssets(envelope.assets)

        val totalItems = envelope.presets.size + envelope.skins.size + normalizedIconPacks.size + envelope.blueprints.size
        if (totalItems == 0) {
            throw BoardPackException("pack contains no presets, skins, icon packs, or blueprints")
        }

        val scriptPreviews = BoardPresetCompiler.scanScripts(envelope)
        val hasScripts = scriptPreviews.isNotEmpty()
        val normalizedEnvelope = envelope.copy(
            iconPacks = normalizedIconPacks,
            security = BoardSecurityMeta(containsCustomScript = hasScripts),
        )

        val conflicts = mutableListOf<PackConflictItem>()
        envelope.presets.forEach { p ->
            catalog.presets[p.id]?.let { conflicts += PackConflictItem("preset", p.id, it.origin) }
        }
        envelope.skins.forEach { s ->
            catalog.skins[s.id]?.let { conflicts += PackConflictItem("skin", s.id, it.origin) }
        }
        normalizedIconPacks.forEach { ip ->
            catalog.iconPacks[ip.id]?.let { conflicts += PackConflictItem("icon-pack", ip.id, it.origin) }
        }
        envelope.blueprints.forEach { bp ->
            catalog.blueprints[bp.id]?.let { conflicts += PackConflictItem("blueprint", bp.id, it.origin) }
        }

        return PackInspectResult(
            envelope = normalizedEnvelope,
            containsCustomScript = hasScripts,
            scriptPreviews = scriptPreviews,
            conflicts = conflicts,
            presetCount = normalizedEnvelope.presets.size,
            skinCount = normalizedEnvelope.skins.size,
            iconPackCount = normalizedEnvelope.iconPacks.size,
            blueprintCount = normalizedEnvelope.blueprints.size,
            assetCount = normalizedEnvelope.assets.size + normalizedEnvelope.blueprints.sumOf { it.assets.size },
        )
    }

    /** Step 5 atomic disk commit with conflict handling and user icon-pack quota enforcement. */
    suspend fun importPack(
        raw: String,
        conflictStrategy: PackConflictStrategy = PackConflictStrategy.KEEP_COPY,
    ): PackImportReport {
        val inspected = inspect(raw)
        val catalog = registry.ensureLoaded()
        val env = inspected.envelope

        var importedPresets = 0
        var importedSkins = 0
        var importedIcons = 0
        var importedBlueprints = 0
        var skipped = 0
        val renamed = linkedMapOf<String, String>()

        // Enforce user icon-pack budget before writing anything
        if (env.iconPacks.isNotEmpty()) {
            val existingUserPacks = catalog.iconPacks.values.filter { it.origin == BoardAssetOrigin.USER }
            val incomingNewCount = env.iconPacks.count { it.id !in catalog.iconPacks || conflictStrategy == PackConflictStrategy.KEEP_COPY }
            if (existingUserPacks.size + incomingNewCount > MAX_USER_ICON_PACKS) {
                throw BoardPackException("user icon pack limit reached (max $MAX_USER_ICON_PACKS packs)")
            }
            val existingUserBytes = withContext(Dispatchers.IO) {
                registry.userDirFor(BoardPresetRegistry.DIR_ICONS).listFiles().orEmpty().sumOf { it.length() }
            }
            val incomingBytes = env.iconPacks.sumOf {
                JsonInstant.encodeToString(BoardIconPackSpec.serializer(), it).toByteArray().size.toLong()
            }
            if (existingUserBytes + incomingBytes > MAX_USER_ICON_PACKS_TOTAL_BYTES) {
                throw BoardPackException("user icon packs exceed total budget (${MAX_USER_ICON_PACKS_TOTAL_BYTES / 1024} KB)")
            }
        }

        withContext(Dispatchers.IO) {
            fun resolveId(originalId: String, existingIds: Set<String>, maxLen: Int = 63): String? {
                if (originalId !in existingIds) return originalId
                return when (conflictStrategy) {
                    PackConflictStrategy.OVERWRITE -> originalId
                    PackConflictStrategy.SKIP -> null
                    PackConflictStrategy.KEEP_COPY -> {
                        val suffix = Uuid.random().toString().take(6)
                        val prefixLimit = (maxLen - 7).coerceAtLeast(1)
                        val candidate = "${originalId.take(prefixLimit)}-$suffix"
                        renamed[originalId] = candidate
                        candidate
                    }
                }
            }

            val presetIds = catalog.presets.keys.toMutableSet()
            for (preset in env.presets) {
                val targetId = resolveId(preset.id, presetIds)
                if (targetId == null) {
                    skipped++
                    continue
                }
                val finalPreset = preset.copy(
                    id = targetId,
                    security = BoardSecurityMeta(containsCustomScript = BoardPresetCompiler.presetContainsScript(preset)),
                )
                atomicWriteJson(
                    dir = registry.userDirFor(BoardPresetRegistry.DIR_PRESETS),
                    id = targetId,
                    content = EXPORT_JSON.encodeToString(BoardPresetSpec.serializer(), finalPreset),
                )
                presetIds += targetId
                importedPresets++
            }

            val skinIds = catalog.skins.keys.toMutableSet()
            for (skin in env.skins) {
                val targetId = resolveId(skin.id, skinIds)
                if (targetId == null) {
                    skipped++
                    continue
                }
                val finalSkin = skin.copy(id = targetId)
                atomicWriteJson(
                    dir = registry.userDirFor(BoardPresetRegistry.DIR_SKINS),
                    id = targetId,
                    content = EXPORT_JSON.encodeToString(BoardSkinSpec.serializer(), finalSkin),
                )
                skinIds += targetId
                importedSkins++
            }

            val iconPackIds = catalog.iconPacks.keys.toMutableSet()
            for (pack in env.iconPacks) {
                val targetId = resolveId(pack.id, iconPackIds, maxLen = 40)
                if (targetId == null) {
                    skipped++
                    continue
                }
                if (!BoardIdentifiers.ICON_PACK_ID.matches(targetId) || targetId == BoardIconPackValidator.RESERVED_BUILTIN_PACK) {
                    throw BoardPackException("invalid target icon pack id \"$targetId\"")
                }
                val finalPack = pack.copy(id = targetId)
                atomicWriteJson(
                    dir = registry.userDirFor(BoardPresetRegistry.DIR_ICONS),
                    id = targetId,
                    content = EXPORT_JSON.encodeToString(BoardIconPackSpec.serializer(), finalPack),
                )
                iconPackIds += targetId
                importedIcons++
            }

            val blueprintIds = catalog.blueprints.keys.toMutableSet()
            for (bp in env.blueprints) {
                val targetId = resolveId(bp.id, blueprintIds)
                if (targetId == null) {
                    skipped++
                    continue
                }
                val mergedAssets = if (env.assets.isEmpty()) bp.assets else (bp.assets + env.assets)
                val finalBp = bp.copy(id = targetId, assets = mergedAssets)
                atomicWriteJson(
                    dir = registry.userDirFor(BoardPresetRegistry.DIR_BLUEPRINTS),
                    id = targetId,
                    content = EXPORT_JSON.encodeToString(BoardBlueprintSpec.serializer(), finalBp),
                )
                blueprintIds += targetId
                importedBlueprints++
            }
        }

        registry.reload()
        return PackImportReport(
            importedPresets = importedPresets,
            importedSkins = importedSkins,
            importedIconPacks = importedIcons,
            importedBlueprints = importedBlueprints,
            skippedCount = skipped,
            renamedIds = renamed,
        )
    }

    private fun atomicWriteJson(dir: File, id: String, content: String) {
        if (!BoardIdentifiers.isSafeAssetId(id)) {
            throw BoardPackException("unsafe target id \"$id\"")
        }
        dir.mkdirs()
        val target = File(dir, "$id.json")
        val dirCanon = dir.canonicalFile.toPath()
        val targetCanon = target.canonicalFile.toPath()
        if (!targetCanon.startsWith(dirCanon)) {
            throw BoardPackException("target path escapes registry directory")
        }
        val tmp = File(dir, ".tmp-${Uuid.random().toString().take(8)}.json")
        try {
            tmp.writeText(content)
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun validateEmbeddedAssets(assets: Map<String, String>) {
        if (assets.isEmpty()) return
        var totalDecoded = 0L
        for ((name, uri) in assets) {
            if (!ASSET_NAME_REGEX.matches(name)) {
                throw BoardPackException("invalid embedded asset name \"$name\"")
            }
            val match = SAFE_DATA_IMAGE_URI.matchEntire(uri.trim())
                ?: throw BoardPackException("embedded asset \"$name\" must be base64 png/jpeg/webp/gif data URI")
            val b64 = match.groupValues[2].replace(Regex("\\s+"), "")
            if (b64.length > (MAX_SINGLE_ASSET_BYTES + 2) / 3 * 4) {
                throw BoardPackException("embedded asset \"$name\" exceeds ${MAX_SINGLE_ASSET_BYTES / 1024} KB")
            }
            val decoded = runCatching { Base64.getDecoder().decode(b64) }.getOrNull()
                ?: throw BoardPackException("embedded asset \"$name\" has invalid base64")
            if (decoded.size > MAX_SINGLE_ASSET_BYTES) {
                throw BoardPackException("embedded asset \"$name\" exceeds ${MAX_SINGLE_ASSET_BYTES / 1024} KB")
            }
            totalDecoded += decoded.size
            if (totalDecoded > MAX_TOTAL_ASSETS_BYTES) {
                throw BoardPackException("embedded assets exceed ${MAX_TOTAL_ASSETS_BYTES / 1024} KB total")
            }
        }
    }

    companion object {
        const val MAX_PACK_BYTES = 4 * 1024 * 1024
        const val MAX_PACK_DEPTH = 24
        const val MAX_SINGLE_ASSET_BYTES = 256 * 1024
        const val MAX_TOTAL_ASSETS_BYTES = 2 * 1024 * 1024
        const val MAX_USER_ICON_PACKS = 16
        const val MAX_USER_ICON_PACKS_TOTAL_BYTES = 2 * 1024 * 1024L

        private val VALID_PRESET_CATEGORIES = setOf("dock", "card", "image", "map", "tray")
        private val ASSET_NAME_REGEX = Regex("[\\w-][\\w.-]{0,79}")
        private val SAFE_DATA_IMAGE_URI = Regex("^data:image/(png|jpeg|webp|gif);base64,([A-Za-z0-9+/=\\r\\n]+)$", RegexOption.IGNORE_CASE)

        @OptIn(ExperimentalSerializationApi::class)
        val EXPORT_JSON = Json {
            prettyPrint = true
            encodeDefaults = false
            explicitNulls = false
            ignoreUnknownKeys = true
        }

        /** Bounded UTF-8 stream reader preventing OOM bombs before JSON parsing. */
        fun readBoundedUtf8(input: InputStream, maxBytes: Int = MAX_PACK_BYTES): String {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) {
                    throw BoardPackException("file exceeds ${maxBytes / 1024} KB limit")
                }
                out.write(buf, 0, n)
            }
            return out.toString(Charsets.UTF_8.name())
        }

        /**
         * Single-pass linear-time size & JSON bracket nesting depth preflight (runs BEFORE `parseToJsonElement`
         * to eliminate `StackOverflowError` on adversarial deeply nested inputs).
         */
        fun checkRawLimits(raw: String, maxBytes: Int = MAX_PACK_BYTES, maxDepth: Int = MAX_PACK_DEPTH) {
            val byteSize = raw.toByteArray(Charsets.UTF_8).size
            if (byteSize > maxBytes) {
                throw BoardPackException("JSON exceeds ${maxBytes / 1024} KB limit")
            }
            var depth = 0
            var inString = false
            var escaped = false
            for (ch in raw) {
                if (inString) {
                    if (escaped) {
                        escaped = false
                    } else if (ch == '\\') {
                        escaped = true
                    } else if (ch == '"') {
                        inString = false
                    }
                    continue
                }
                when (ch) {
                    '"' -> inString = true
                    '{', '[' -> {
                        depth++
                        if (depth > maxDepth) {
                            throw BoardPackException("JSON nesting depth exceeds limit ($maxDepth)")
                        }
                    }
                    '}', ']' -> if (depth > 0) depth--
                }
            }
        }

        private val PHASE4A_NODE_TYPES = setOf(
            "artifact",
            "graph",
            "messenger",
            "corkboard",
            "radar",
            "initiative",
            "dice_log",
            "ambient",
        )

        /**
         * Computes the minimum runtime version required to run [presets], [blueprints], and optional raw panel
         * contents (Ruling 10-8 & Phase 4A P1-1): takes the maximum across declared requirements, preset templates
         * and docks, `themeDefaults.ambient`, blueprint `theme.set`/`theme.merge`, and simulated post-`panel.replace`
         * component/dock trees (`4` for Phase 4A modules / interactive clock / `theme.ambient`, `3` for Phase 3 maps,
         * `2` floor for backward compatibility with 2.98).
         */
        fun requiredRuntimeVersion(
            presets: List<BoardPresetSpec> = emptyList(),
            blueprints: List<BoardBlueprintSpec> = emptyList(),
            extraContents: List<String?> = emptyList(),
        ): Int {
            var version = 2
            extraContents.forEach { version = maxOf(version, contentRuntimeVersion(it)) }
            for (preset in presets) {
                version = maxOf(version, preset.requires.minRuntimeVersion)
                if (themeHasAmbient(preset.themeDefaults)) version = maxOf(version, 4)
                preset.template?.let { version = maxOf(version, jsonRuntimeVersion(it)) }
                preset.dockFallback?.let { version = maxOf(version, jsonRuntimeVersion(it)) }
            }
            for (bp in blueprints) {
                val ops = runCatching { BoardOp.parseList(bp.ops) }.getOrDefault(emptyList())
                val simContent = linkedMapOf<String, String>()
                val simDock = linkedMapOf<String, String>()
                val simType = linkedMapOf<String, BoardPanelType>()
                for (op in ops) {
                    when (op) {
                        is BoardOp.ThemeSet -> if (themeHasAmbient(op.theme)) version = maxOf(version, 4)
                        is BoardOp.ThemeMerge -> if (themeHasAmbient(op.patch)) version = maxOf(version, 4)
                        is BoardOp.PanelAdd -> {
                            simType[op.id] = op.type
                            simContent[op.id] = op.content
                            if (op.dock != null) simDock[op.id] = op.dock
                            if (op.type == BoardPanelType.COMPONENT) {
                                version = maxOf(version, contentRuntimeVersion(op.content))
                                version = maxOf(version, contentRuntimeVersion(op.dock))
                            }
                        }
                        is BoardOp.PanelSet -> {
                            op.type?.let { simType[op.id] = it }
                            op.content?.let { simContent[op.id] = it }
                            op.dock?.let { if (it.isBlank()) simDock.remove(op.id) else simDock[op.id] = it }
                            if ((simType[op.id] ?: op.type) != BoardPanelType.FREE) {
                                version = maxOf(version, contentRuntimeVersion(op.content))
                                version = maxOf(version, contentRuntimeVersion(op.dock))
                            }
                        }
                        is BoardOp.PanelReplace -> {
                            val targetMap = if (op.dock) simDock else simContent
                            val cur = targetMap[op.id]
                            if (cur != null && op.old.isNotEmpty()) {
                                val first = cur.indexOf(op.old)
                                if (first >= 0 && cur.indexOf(op.old, first + 1) < 0) {
                                    val replaced = cur.replaceRange(first, first + op.old.length, op.new)
                                    targetMap[op.id] = replaced
                                    if (simType[op.id] != BoardPanelType.FREE) {
                                        version = maxOf(version, contentRuntimeVersion(replaced))
                                    }
                                }
                            }
                        }
                        is BoardOp.PanelRemove -> {
                            simType.remove(op.id)
                            simContent.remove(op.id)
                            simDock.remove(op.id)
                        }
                        else -> Unit
                    }
                }
            }
            return version
        }

        private fun themeHasAmbient(theme: JsonObject): Boolean {
            val amb = theme["ambient"] ?: return false
            return when (amb) {
                is kotlinx.serialization.json.JsonPrimitive -> amb.isString && amb.content.isNotBlank() && amb.content.lowercase() != "none"
                is JsonObject -> amb.str("effect")?.trim()?.takeIf { it.isNotEmpty() && !it.equals("none", ignoreCase = true) } != null
                else -> false
            }
        }

        private fun contentRuntimeVersion(raw: String?): Int {
            val t = raw?.trim().orEmpty()
            if (!t.startsWith("{") && !t.startsWith("[")) return 2
            val el = runCatching { JsonInstant.parseToJsonElement(t) }.getOrNull() ?: return 2
            return jsonRuntimeVersion(el)
        }

        private fun jsonRuntimeVersion(el: JsonElement): Int = when (el) {
            is JsonArray -> el.fold(2) { acc, item -> maxOf(acc, jsonRuntimeVersion(item)) }
            is JsonObject -> {
                var v = 2
                val nodeType = el.str("type")?.trim()?.lowercase()
                if (nodeType in PHASE4A_NODE_TYPES) {
                    return 4
                }
                if (nodeType == "clock") {
                    val interactive = (el["interactive"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.equals("true", ignoreCase = true) == true
                    val showControls = (el["showControls"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.equals("true", ignoreCase = true) == true
                    if (interactive || showControls) return 4
                }
                if (BoardMap.isV2(el)) {
                    if (BoardMap.isTerrainLocked(el)) v = maxOf(v, 3)
                    for (layer in BoardMap.layers(el)) {
                        if ((layer["grid"] as? JsonObject)?.str("type") == "free") v = maxOf(v, 3)
                        if (BoardMap.isFogEnabled(layer)) v = maxOf(v, 3)
                        if ((layer["vectors"] as? JsonArray)?.isNotEmpty() == true) v = maxOf(v, 3)
                    }
                }
                for (child in el.values) {
                    v = maxOf(v, jsonRuntimeVersion(child))
                    if (v >= 4) return 4
                }
                v
            }
            else -> 2
        }

        private fun referencedIconPacks(el: JsonElement?): List<String> {
            if (el == null) return emptyList()
            val out = linkedSetOf<String>()
            fun visit(node: JsonElement) {
                when (node) {
                    is JsonArray -> node.forEach(::visit)
                    is JsonObject -> {
                        node.str("iconPack")?.trim()?.takeIf { BoardIdentifiers.ICON_PACK_ID.matches(it) }?.let(out::add)
                        node.str("icon")?.trim()?.let { iconRef ->
                            val slash = iconRef.indexOf('/')
                            if (slash > 0) {
                                val pack = iconRef.substring(0, slash)
                                if (BoardIdentifiers.ICON_PACK_ID.matches(pack)) out += pack
                            } else if (iconRef.isNotEmpty() && node.str("type") == "icon" && BoardIdentifiers.ICON_ID.matches(iconRef)) {
                                out += BoardIconPackValidator.RESERVED_BUILTIN_PACK
                            }
                        }
                        node.values.forEach(::visit)
                    }
                    else -> Unit
                }
            }
            visit(el)
            return out.toList()
        }

        /** Exports a single board panel as a reusable `.rkboard.json` preset envelope. */
        fun exportPanel(
            panelId: String,
            title: String,
            type: BoardPanelType,
            content: String,
            dock: String?,
            pinned: Boolean,
            collapsed: Boolean,
            background: Boolean,
            bare: Boolean,
            dockOnly: Boolean,
            tray: Boolean,
        ): String {
            val safeSuffix = panelId.replace(Regex("[^a-zA-Z0-9_-]"), "_").trim('_').ifEmpty { "panel" }.take(32)
            val parsedTemplate = if (type == BoardPanelType.COMPONENT) {
                runCatching { JsonInstant.parseToJsonElement(content) }.getOrNull()
            } else null
            val parsedDock = dock?.takeIf { it.isNotBlank() }?.let { d ->
                val t = d.trim()
                if (type == BoardPanelType.COMPONENT && (t.startsWith("{") || t.startsWith("["))) {
                    runCatching { JsonInstant.parseToJsonElement(t) }.getOrNull()
                } else null
            }
            val hasV2Map = parsedTemplate != null && BoardMap.walkV2Maps(parsedTemplate).isNotEmpty()
            val category = when {
                dockOnly -> "dock"
                tray -> "tray"
                hasV2Map -> "map"
                else -> "card"
            }
            val presetId = "$category.user_$safeSuffix"
            val dockHtml = dock?.takeIf { it.isNotBlank() && parsedDock == null }
            val preset = BoardPresetSpec(
                id = presetId,
                category = category,
                name = title.ifBlank { panelId },
                description = "Exported panel \"$panelId\"",
                panelDefaults = BoardPresetPanelDefaults(
                    type = type.name.lowercase(),
                    pinned = pinned,
                    collapsed = collapsed,
                    background = background,
                    bare = bare,
                    dockOnly = dockOnly,
                    tray = tray,
                ),
                template = parsedTemplate,
                dockFallback = parsedDock,
                htmlTemplate = if (type == BoardPanelType.FREE) content else null,
                dockHtmlTemplate = dockHtml,
            )
            val hasScript = BoardPresetCompiler.presetContainsScript(preset)
            val minVersion = requiredRuntimeVersion(presets = listOf(preset))
            val iconPacks = (referencedIconPacks(parsedTemplate) + referencedIconPacks(parsedDock)).distinct()
            val requires = BoardPackRequires(minRuntimeVersion = minVersion, iconPacks = iconPacks)
            val finalPreset = preset.copy(
                requires = requires,
                security = BoardSecurityMeta(containsCustomScript = hasScript),
            )
            val envelope = BoardPackEnvelope(
                id = "pack.$presetId",
                kind = "preset",
                name = finalPreset.name,
                author = "user",
                requires = requires,
                security = BoardSecurityMeta(containsCustomScript = hasScript),
                presets = listOf(finalPreset),
            )
            return EXPORT_JSON.encodeToString(BoardPackEnvelope.serializer(), envelope)
        }

        /** Exports a complete board (panels, optional theme, optional state, optional guide) as a blueprint `.rkboard.json`. */
        fun exportBoard(
            boardName: String,
            guide: String,
            snapshot: BoardSnapshot,
            blobs: Map<String, String>,
            includeTheme: Boolean = true,
            includeState: Boolean = true,
            includeGuide: Boolean = true,
            embeddedAssets: Map<String, String> = emptyMap(),
        ): String {
            val ops = buildJsonArray {
                if (includeTheme && snapshot.theme.isNotEmpty()) {
                    add(buildJsonObject {
                        put("op", "theme.set")
                        put("value", snapshot.theme)
                    })
                }
                snapshot.panels.forEach { panel ->
                    add(buildJsonObject {
                        put("op", "panel.add")
                        put("id", panel.id)
                        put("title", panel.title)
                        put("type", panel.type.name.lowercase())
                        put("content", blobs[panel.contentHash].orEmpty())
                        panel.dockHash?.let { blobs[it] }?.takeIf { it.isNotBlank() }?.let { put("dock", it) }
                        if (panel.pinned) put("pinned", true)
                        if (panel.collapsed) put("collapsed", true)
                        if (panel.background) put("background", true)
                        if (panel.bare) put("bare", true)
                        if (panel.dockOnly) put("dockOnly", true)
                        if (panel.tray) put("tray", true)
                        if (panel.userLocked) put("userLocked", true)
                        panel.presetId?.let { put("presetId", it) }
                    })
                }
                if (includeState && snapshot.state.isNotEmpty()) {
                    add(buildJsonObject {
                        put("op", "state.set")
                        put("value", snapshot.state)
                    })
                }
            }
            val bpId = "blueprint.user_${Uuid.random().toString().take(8)}"
            val bp = BoardBlueprintSpec(
                id = bpId,
                name = boardName.ifBlank { "Board" },
                guide = if (includeGuide) guide else "",
                ops = ops,
            )
            val minVersion = requiredRuntimeVersion(blueprints = listOf(bp))
            val rawEnvelope = BoardPackEnvelope(
                id = "pack.$bpId",
                kind = "blueprint",
                name = bp.name,
                author = "user",
                requires = BoardPackRequires(minRuntimeVersion = minVersion),
                blueprints = listOf(bp),
                assets = embeddedAssets,
            )
            val hasScript = BoardPresetCompiler.scanScripts(rawEnvelope).isNotEmpty()
            val finalEnvelope = rawEnvelope.copy(security = BoardSecurityMeta(containsCustomScript = hasScript))
            return EXPORT_JSON.encodeToString(BoardPackEnvelope.serializer(), finalEnvelope)
        }

        /** Exports a user-selected bundle of presets, skins, icon packs, and blueprints into one `.rkboard.json`. */
        fun exportSelection(
            bundleName: String,
            presets: List<BoardPresetSpec> = emptyList(),
            skins: List<BoardSkinSpec> = emptyList(),
            iconPacks: List<BoardIconPackSpec> = emptyList(),
            blueprints: List<BoardBlueprintSpec> = emptyList(),
        ): String {
            val total = presets.size + skins.size + iconPacks.size + blueprints.size
            if (total == 0) throw BoardPackException("nothing selected to export")
            val kind = when {
                total == 1 && presets.size == 1 -> "preset"
                total == 1 && skins.size == 1 -> "skin"
                total == 1 && iconPacks.size == 1 -> "icon-pack"
                total == 1 && blueprints.size == 1 -> "blueprint"
                else -> "pack"
            }
            // Two blueprints may use the same filename for different pictures.
            val singleBoard = blueprints.singleOrNull()
            val minVersion = requiredRuntimeVersion(presets = presets, blueprints = blueprints)
            val rawEnvelope = BoardPackEnvelope(
                id = "pack.user_${Uuid.random().toString().take(8)}",
                kind = kind,
                name = bundleName.ifBlank { "Board Pack" },
                author = "user",
                requires = BoardPackRequires(minRuntimeVersion = minVersion),
                skins = skins,
                iconPacks = iconPacks,
                presets = presets,
                blueprints = if (singleBoard == null) blueprints else listOf(singleBoard.copy(assets = emptyMap())),
                assets = singleBoard?.assets.orEmpty(),
            )
            val hasScript = BoardPresetCompiler.scanScripts(rawEnvelope).isNotEmpty()
            val finalEnvelope = rawEnvelope.copy(security = BoardSecurityMeta(containsCustomScript = hasScript))
            return EXPORT_JSON.encodeToString(BoardPackEnvelope.serializer(), finalEnvelope)
        }
    }
}
