package me.rerere.rikkihub.data.board

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkihub.data.db.entity.BoardEntity
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.data.repository.BundlePublishResult
import me.rerere.rikkihub.data.repository.decodeSettings
import me.rerere.rikkihub.data.repository.toSnapshot
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.tavern.card.CharacterCard
import java.io.File
import java.security.MessageDigest
import java.util.Base64

data class BundledBoardInfo(
    val packName: String,
    val panelCount: Int,
    val assetCount: Int,
    val containsCustomScript: Boolean,
    val scriptSnippets: List<String>,
    val digestSha256: String,
    val rawPackJson: String,
    val warnings: List<String>,
)

/**
 * Bridge between Tavern [CharacterCard] (`extensions.rikkihub_board`) and RikkiHub board packs (E3).
 *
 * Security & compatibility guarantees:
 * - P0-1: Default card export (`includeGmSecrets = false`) projects state via [BoardStateFilter] +
 *   [BoardMap.fogFilterState] and maps via [BoardMap.projectMapForViewer], and bundles ONLY
 *   `asset:<name>` files reachable from the projected board (never enumerating the board directory).
 * - P0-3: Extraction never executes scripts and returns full, untruncated script snippets;
 *   materialization re-validates the exact pack JSON before writing.
 * - P0-4: Enforces a single executable blueprint, merges blueprint + envelope assets with conflict
 *   & quota checks, and delegates publication to [BoardRepository.createConversationBoardFromBundle].
 */
object BoardCharacterPackBridge {
    const val EXTENSION_KEY = "rikkihub_board"
    const val MAX_BUNDLED_PACK_BYTES = 1_536 * 1024

    private val ASSET_REF_REGEX = Regex("asset:([\\w-][\\w.-]{0,79})")
    private val SAFE_DATA_IMAGE_URI =
        Regex("^data:image/(png|jpeg|webp|gif);base64,([A-Za-z0-9+/=\\r\\n]+)$", RegexOption.IGNORE_CASE)

    private object EmptyAssetSource : BoardAssetSource {
        override fun list(relativeDir: String): List<String> = emptyList()
        override fun readText(relativePath: String): String? = null
    }

    private val inspectCodec: BoardPackCodec by lazy {
        BoardPackCodec(BoardPresetRegistry(EmptyAssetSource, File(".")))
    }

    /**
     * Validates [packJson] (UTF-8 size <= [maxBytes], depth limits, valid pack schema, single
     * executable blueprint) and stores it under `extensions.rikkihub_board`.
     */
    fun attachBoardPack(
        card: CharacterCard,
        packJson: String,
        maxBytes: Int = MAX_BUNDLED_PACK_BYTES,
    ): CharacterCard {
        val utf8Bytes = packJson.toByteArray(Charsets.UTF_8)
        if (utf8Bytes.size > maxBytes) {
            throw BoardPackException(
                "Bundled board pack exceeds ${maxBytes / 1024} KB limit (${(utf8Bytes.size + 1023) / 1024} KB)"
            )
        }
        BoardPackCodec.checkRawLimits(packJson, maxBytes, BoardPackCodec.MAX_PACK_DEPTH)
        val parsedObj = try {
            JsonInstant.parseToJsonElement(packJson).jsonObject
        } catch (e: Exception) {
            throw BoardPackException("Bundled board pack must be a JSON object: ${e.message}")
        }
        val inspected = inspectCodec.inspectAgainst(packJson, BoardPresetCatalog())
        validateExecutableSingleBlueprint(inspected.envelope)
        return card.withExtension(EXTENSION_KEY, parsedObj)
    }

    /** Removes any bundled board pack extension from [card]. */
    fun removeBoardPack(card: CharacterCard): CharacterCard =
        card.withExtension(EXTENSION_KEY, null)

    /**
     * Inspects `card.extensions["rikkihub_board"]` without throwing. Returns null when absent,
     * oversized (> [MAX_BUNDLED_PACK_BYTES]), malformed, or not a valid single-blueprint board pack.
     */
    fun extractBundledPack(
        card: CharacterCard,
        registry: BoardPresetRegistry? = null,
    ): BundledBoardInfo? = runCatching {
        val extObj = card.extensions[EXTENSION_KEY] as? JsonObject ?: return null
        val raw = JsonInstant.encodeToString(JsonObject.serializer(), extObj)
        val utf8 = raw.toByteArray(Charsets.UTF_8)
        if (utf8.size > MAX_BUNDLED_PACK_BYTES) return null
        BoardPackCodec.checkRawLimits(raw, MAX_BUNDLED_PACK_BYTES, BoardPackCodec.MAX_PACK_DEPTH)
        val catalog = registry?.catalog?.value ?: BoardPresetCatalog()
        val inspected = inspectCodec.inspectAgainst(raw, catalog)
        val validated = validateExecutableSingleBlueprint(inspected.envelope)
        val warnings = buildList {
            if (inspected.containsCustomScript) {
                add("Contains custom script panels (sandboxed iframe; requires explicit review before enabling).")
            }
            val extraAssets = inspected.presetCount + inspected.skinCount + inspected.iconPackCount
            if (extraAssets > 0) {
                add("Pack also includes $extraAssets catalog asset(s); only the board blueprint will be instantiated.")
            }
        }
        BundledBoardInfo(
            packName = validated.blueprint.name.ifBlank { inspected.envelope.name },
            panelCount = validated.simulatedSnapshot.panels.size,
            assetCount = validated.decodedAssets.size,
            containsCustomScript = inspected.containsCustomScript,
            scriptSnippets = inspected.scriptPreviews.map { p -> "${p.title} (${p.itemId})\n${p.source}" },
            digestSha256 = sha256Hex(utf8),
            rawPackJson = raw,
            warnings = warnings,
        )
    }.getOrNull()

    /**
     * Exports [boardId]'s current head revision as a self-contained board pack suitable for embedding
     * into a Tavern character card.
     *
     * When [includeGmSecrets] is false (default, P0-1), strips hidden/secret fields & fog-occluded
     * map/entity data and bundles ONLY reachable `asset:<name>` images from the projected board.
     */
    suspend fun exportBoardPackForCard(
        boardId: String,
        includeGmSecrets: Boolean,
        repository: BoardRepository,
        registry: BoardPresetRegistry? = null,
    ): Result<String> = runCatching {
        val board = repository.getBoard(boardId)
            ?: throw BoardPackException("Board \"$boardId\" not found")
        val headRevision = board.headRevisionId?.let { repository.getRevision(it) }
        val rawSnapshot = headRevision?.toSnapshot() ?: BoardSnapshot()
        val rawBlobs = repository.loadBlobs(boardId, rawSnapshot.panels)
        val settings = board.decodeSettings()

        val (exportSnapshot, exportBlobs) = if (includeGmSecrets) {
            rawSnapshot to rawBlobs
        } else {
            projectSnapshotForPlayerExport(rawSnapshot, rawBlobs)
        }

        val reachableNames = collectReachableAssetNames(exportSnapshot, exportBlobs)
        val embeddedAssets = encodeReachableAssets(boardId, reachableNames, repository)

        val packJson = BoardPackCodec.exportBoard(
            boardName = board.name,
            guide = settings.instructions,
            snapshot = exportSnapshot,
            blobs = exportBlobs,
            includeTheme = true,
            includeState = true,
            includeGuide = true,
            embeddedAssets = embeddedAssets,
        )
        val utf8Bytes = packJson.toByteArray(Charsets.UTF_8)
        if (utf8Bytes.size > MAX_BUNDLED_PACK_BYTES) {
            throw BoardPackException(
                "Bundled board pack (${(utf8Bytes.size + 1023) / 1024} KB) exceeds ${MAX_BUNDLED_PACK_BYTES / 1024} KB limit; reduce embedded images or disable attachment."
            )
        }
        // Final sanity verification against codec
        val catalog = registry?.catalog?.value ?: BoardPresetCatalog()
        inspectCodec.inspectAgainst(packJson, catalog)
        packJson
    }

    /**
     * Re-validates [rawPackJson], verifies single executable blueprint & merged assets, and
     * atomically publishes a conversation board via [BoardRepository.createConversationBoardFromBundle].
     */
    suspend fun materializeForConversation(
        rawPackJson: String,
        conversationId: String,
        assistantId: String?,
        repository: BoardRepository,
        registry: BoardPresetRegistry? = null,
    ): Result<BoardEntity> = runCatching {
        val utf8 = rawPackJson.toByteArray(Charsets.UTF_8)
        if (utf8.size > MAX_BUNDLED_PACK_BYTES) {
            throw BoardPackException("Bundled board pack exceeds ${MAX_BUNDLED_PACK_BYTES / 1024} KB limit")
        }
        BoardPackCodec.checkRawLimits(rawPackJson, MAX_BUNDLED_PACK_BYTES, BoardPackCodec.MAX_PACK_DEPTH)
        val catalog = registry?.catalog?.value ?: BoardPresetCatalog()
        val inspected = inspectCodec.inspectAgainst(rawPackJson, catalog)
        val validated = validateExecutableSingleBlueprint(inspected.envelope)

        val boardName = validated.blueprint.name.ifBlank { inspected.envelope.name }.ifBlank { "Board" }
        val settings = BoardSettings(instructions = validated.blueprint.guide)
        when (
            val publish = repository.createConversationBoardFromBundle(
                conversationId = conversationId,
                assistantId = assistantId,
                name = boardName,
                settings = settings,
                ops = validated.ops,
                assets = validated.decodedAssets,
            )
        ) {
            is BundlePublishResult.Created -> publish.board
            is BundlePublishResult.AlreadyBound ->
                throw IllegalStateException("Conversation already has an active board (${publish.existingBoardId})")
            is BundlePublishResult.Invalid ->
                throw BoardPackException(publish.reason)
        }
    }

    private data class ValidatedBlueprintBundle(
        val blueprint: BoardBlueprintSpec,
        val ops: List<BoardOp>,
        val simulatedSnapshot: BoardSnapshot,
        val decodedAssets: Map<String, ByteArray>,
    )

    private fun validateExecutableSingleBlueprint(envelope: BoardPackEnvelope): ValidatedBlueprintBundle {
        if (envelope.blueprints.size != 1) {
            throw BoardPackException(
                "Bundled character board pack must contain exactly 1 blueprint (found ${envelope.blueprints.size})"
            )
        }
        val bp = envelope.blueprints.first()
        val ops = try {
            BoardOp.parseList(bp.ops)
        } catch (e: BoardOpException) {
            throw BoardPackException("Invalid blueprint ops: ${e.message}")
        }
        val edit = try {
            BoardSnapshot().apply(ops) { hash -> error("missing blob $hash") }
        } catch (e: Exception) {
            throw BoardPackException("Blueprint failed validation: ${e.message}")
        }
        val mergedAssetUris = linkedMapOf<String, String>()
        for ((name, uri) in bp.assets) {
            mergedAssetUris[name] = uri.trim()
        }
        for ((name, uri) in envelope.assets) {
            val trimmed = uri.trim()
            val existing = mergedAssetUris[name]
            if (existing != null && existing != trimmed) {
                throw BoardPackException("Conflicting embedded asset \"$name\" between blueprint and pack envelope")
            }
            mergedAssetUris[name] = trimmed
        }
        val decodedAssets = decodeStrictAssets(mergedAssetUris)
        return ValidatedBlueprintBundle(
            blueprint = bp,
            ops = ops,
            simulatedSnapshot = edit.snapshot,
            decodedAssets = decodedAssets,
        )
    }

    private fun decodeStrictAssets(assetUris: Map<String, String>): Map<String, ByteArray> {
        if (assetUris.isEmpty()) return emptyMap()
        val out = linkedMapOf<String, ByteArray>()
        var total = 0L
        for ((name, uri) in assetUris) {
            if (!BoardRepository.isValidAssetName(name)) {
                throw BoardPackException("Invalid embedded asset name \"$name\"")
            }
            val match = SAFE_DATA_IMAGE_URI.matchEntire(uri)
                ?: throw BoardPackException("Embedded asset \"$name\" must be a base64 png/jpeg/webp/gif data URI")
            val b64 = match.groupValues[2].replace(Regex("\\s+"), "")
            val decoded = runCatching { Base64.getDecoder().decode(b64) }.getOrNull()
                ?: throw BoardPackException("Embedded asset \"$name\" has invalid base64 payload")
            if (decoded.size > BoardPackCodec.MAX_SINGLE_ASSET_BYTES) {
                throw BoardPackException("Embedded asset \"$name\" exceeds ${BoardPackCodec.MAX_SINGLE_ASSET_BYTES / 1024} KB")
            }
            total += decoded.size
            if (total > BoardPackCodec.MAX_TOTAL_ASSETS_BYTES) {
                throw BoardPackException("Embedded assets exceed ${BoardPackCodec.MAX_TOTAL_ASSETS_BYTES / 1024} KB total")
            }
            out[name] = decoded
        }
        return out
    }

    private fun projectSnapshotForPlayerExport(
        snapshot: BoardSnapshot,
        blobs: Map<String, String>,
    ): Pair<BoardSnapshot, Map<String, String>> {
        val filtered = BoardStateFilter.filterForViewer(
            state = snapshot.state,
            revealHidden = false,
            emitRedactedFlags = false,
        )
        val baseViewerState = BoardMap.fogFilterState(
            snapshot = snapshot,
            blobs = blobs,
            state = filtered.state,
            revealHidden = false,
            omittedEntityIds = filtered.omittedEntityIds,
        )
        val fogOnlyHiddenEntities = BoardMap.collectFogOnlyHiddenEntityIds(
            snapshot = snapshot,
            blobs = blobs,
            state = snapshot.state,
            revealHidden = false,
            omittedEntityIds = filtered.omittedEntityIds,
        )
        val viewerState = if (fogOnlyHiddenEntities.isEmpty()) {
            baseViewerState
        } else {
            val nextState = baseViewerState.toMutableMap()
            (nextState["_entities"] as? JsonObject)?.let { entitiesObj ->
                if (entitiesObj.keys.any { it in fogOnlyHiddenEntities }) {
                    nextState["_entities"] = JsonObject(entitiesObj.filterKeys { it !in fogOnlyHiddenEntities })
                }
            }
            (nextState["_relations"] as? JsonArray)?.let { rels ->
                val kept = rels.filter { el ->
                    val rel = el as? JsonObject ?: return@filter true
                    val from = (rel["from"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    val to = (rel["to"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    from !in fogOnlyHiddenEntities && to !in fogOnlyHiddenEntities
                }
                if (kept.size != rels.size) {
                    nextState["_relations"] = JsonArray(kept)
                }
            }
            JsonObject(nextState)
        }
        val projectedBlobs = linkedMapOf<String, String>()
        val projectedPanels = snapshot.panels.map { panel ->
            val rawContent = blobs[panel.contentHash].orEmpty()
            val projectedContent = if (panel.type == BoardPanelType.COMPONENT) {
                BoardMap.projectMapForViewer(rawContent, revealHidden = false)
            } else {
                rawContent
            }
            val newContentHash = boardContentHash(projectedContent)
            projectedBlobs[newContentHash] = projectedContent

            val rawDock = panel.dockHash?.let { blobs[it] }
            val projectedDock = if (rawDock != null && panel.type == BoardPanelType.COMPONENT) {
                BoardMap.projectMapForViewer(rawDock, revealHidden = false)
            } else {
                rawDock
            }
            val newDockHash = projectedDock?.takeIf { it.isNotBlank() }?.let { dockBody ->
                boardContentHash(dockBody).also { projectedBlobs[it] = dockBody }
            }
            panel.copy(contentHash = newContentHash, dockHash = newDockHash)
        }
        return BoardSnapshot(
            panels = projectedPanels,
            theme = snapshot.theme,
            state = viewerState,
        ) to projectedBlobs
    }

    /** Collects only `asset:<name>` references reachable from [snapshot] and [blobs] (P0-1). */
    internal fun collectReachableAssetNames(
        snapshot: BoardSnapshot,
        blobs: Map<String, String>,
    ): Set<String> {
        val out = linkedSetOf<String>()

        fun scanString(text: String) {
            if (!text.contains("asset:")) return
            ASSET_REF_REGEX.findAll(text).forEach { match ->
                val name = match.groupValues[1]
                if (BoardRepository.isValidAssetName(name)) out += name
            }
        }

        fun scanJson(el: JsonElement) {
            when (el) {
                is JsonPrimitive -> if (el.isString) scanString(el.content)
                is JsonArray -> el.forEach(::scanJson)
                is JsonObject -> el.values.forEach(::scanJson)
            }
        }

        scanJson(snapshot.state)
        scanJson(snapshot.theme)
        for (panel in snapshot.panels) {
            blobs[panel.contentHash]?.let(::scanString)
            panel.dockHash?.let { blobs[it] }?.let(::scanString)
        }
        return out
    }

    private suspend fun encodeReachableAssets(
        boardId: String,
        assetNames: Set<String>,
        repository: BoardRepository,
    ): Map<String, String> = withContext(Dispatchers.IO) {
        if (assetNames.isEmpty()) return@withContext emptyMap()
        val encoded = linkedMapOf<String, String>()
        var totalDecoded = 0L
        for (name in assetNames.sorted()) {
            val file = repository.assetFile(boardId, name) ?: continue
            val mime = imageMimeForExtension(file.extension.lowercase()) ?: continue
            val size = file.length()
            if (size <= 0L || size > BoardPackCodec.MAX_SINGLE_ASSET_BYTES) continue
            if (totalDecoded + size > BoardPackCodec.MAX_TOTAL_ASSETS_BYTES) continue
            val bytes = runCatching { file.readBytes() }.getOrNull() ?: continue
            if (bytes.size > BoardPackCodec.MAX_SINGLE_ASSET_BYTES) continue
            totalDecoded += bytes.size
            val b64 = Base64.getEncoder().encodeToString(bytes)
            encoded[name] = "data:$mime;base64,$b64"
        }
        encoded
    }

    private fun imageMimeForExtension(ext: String): String? = when (ext) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        else -> null
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
