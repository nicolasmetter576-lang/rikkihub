package me.rerere.rikkihub.data.management.adapters.board

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkihub.data.board.BoardBlueprintSpec
import me.rerere.rikkihub.data.board.BoardCoreTypes
import me.rerere.rikkihub.data.board.BoardDiagnostic
import me.rerere.rikkihub.data.board.BoardIdentifiers
import me.rerere.rikkihub.data.board.BoardMap
import me.rerere.rikkihub.data.board.BoardMap.str
import me.rerere.rikkihub.data.board.BoardModules
import me.rerere.rikkihub.data.board.BoardOp
import me.rerere.rikkihub.data.board.BoardOpException
import me.rerere.rikkihub.data.board.BoardPackCodec
import me.rerere.rikkihub.data.board.BoardPackEnvelope
import me.rerere.rikkihub.data.board.BoardPackException
import me.rerere.rikkihub.data.board.BoardPanelType
import me.rerere.rikkihub.data.board.BoardPresetCatalog
import me.rerere.rikkihub.data.board.BoardPresetCompiler
import me.rerere.rikkihub.data.board.BoardPresetParamSpec
import me.rerere.rikkihub.data.board.BoardPresetRegistry
import me.rerere.rikkihub.data.board.BoardPresetSpec
import me.rerere.rikkihub.data.board.BoardSafeCss
import me.rerere.rikkihub.data.board.BoardSecurityMeta
import me.rerere.rikkihub.data.board.BoardSkinResolver
import me.rerere.rikkihub.data.board.BoardSkinSpec
import me.rerere.rikkihub.data.board.BoardSnapshot
import me.rerere.rikkihub.data.board.BoardThemeMode
import me.rerere.rikkihub.data.board.BoardValidationContext
import me.rerere.rikkihub.data.board.PackScriptPreview
import me.rerere.rikkihub.data.board.apply
import me.rerere.rikkihub.data.board.mergePatch
import me.rerere.rikkihub.data.management.adapters.reject
import me.rerere.rikkihub.data.management.adapters.rejectConflict
import me.rerere.rikkihub.data.management.adapters.rejectForbidden
import me.rerere.rikkihub.data.management.adapters.rejectInvalid
import me.rerere.rikkihub.data.management.adapters.rejectNotFound
import me.rerere.rikkihub.data.management.common.DiffLine
import me.rerere.rikkihub.data.management.common.ManagementDomain
import me.rerere.rikkihub.data.management.common.ObjectRef
import me.rerere.rikkihub.data.management.common.ReadSet
import me.rerere.rikkihub.data.management.common.ReadSetEntry
import me.rerere.rikkihub.data.management.common.RetentionNote
import me.rerere.rikkihub.data.management.common.RiskLevel
import me.rerere.rikkihub.data.management.coordinator.ManagementDomainAdapter
import me.rerere.rikkihub.data.management.coordinator.PlanContext
import me.rerere.rikkihub.data.management.coordinator.PlannedMutation
import me.rerere.rikkihub.data.management.ports.BoardAssetCollections
import me.rerere.rikkihub.data.management.ports.BoardAssetKind
import me.rerere.rikkihub.data.management.ports.BoardAssetManagementPort
import me.rerere.rikkihub.data.management.ports.BoardAssetStoreOp
import me.rerere.rikkihub.data.management.ports.ManagementCommand
import me.rerere.rikkihub.data.management.ports.StoreOperation
import me.rerere.rikkihub.data.management.proposal.ProposalErrorCode
import me.rerere.rikkihub.utils.JsonInstant
import java.util.Locale

@Serializable
sealed interface BoardAssetCommand : ManagementCommand {
    override val domain: ManagementDomain get() = ManagementDomain.BOARD_ASSET
    val assetKind: BoardAssetKind

    @Serializable
    data class Create(
        override val assetKind: BoardAssetKind,
        val spec: JsonObject,
    ) : BoardAssetCommand {
        override fun affectedRefs(): List<ObjectRef> {
            val id = (spec["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
            return listOfNotNull(id?.takeIf { it.isNotEmpty() }?.let { BoardAssetCollections.objectRef(assetKind, it) })
        }

        override fun risk(): RiskLevel = RiskLevel.MEDIUM
    }

    @Serializable
    data class Patch(
        override val assetKind: BoardAssetKind,
        val targetId: String,
        /** RFC 7396 merge patch object, or full replacement when [replace] is true. */
        val patch: JsonObject,
        val replace: Boolean = false,
        /** Optional derived user ID when patching a built-in item or saving as a new copy. */
        val newId: String? = null,
        /** Explicit opt-in to create a user override with the same ID as a built-in item. */
        val overrideBuiltin: Boolean = false,
    ) : BoardAssetCommand {
        override fun affectedRefs(): List<ObjectRef> = buildList {
            add(BoardAssetCollections.objectRef(assetKind, targetId))
            newId?.trim()?.takeIf { it.isNotEmpty() && it != targetId }?.let {
                add(BoardAssetCollections.objectRef(assetKind, it))
            }
        }

        override fun risk(): RiskLevel = if (overrideBuiltin) RiskLevel.HIGH else RiskLevel.MEDIUM
    }

    @Serializable
    data class Delete(
        override val assetKind: BoardAssetKind,
        val targetId: String,
    ) : BoardAssetCommand {
        override fun affectedRefs(): List<ObjectRef> =
            listOf(BoardAssetCollections.objectRef(assetKind, targetId))

        override fun risk(): RiskLevel = RiskLevel.HIGH
    }
}

/**
 * Planner adapter for [ManagementDomain.BOARD_ASSET] (`BOARD_PRESET`, `BOARD_SKIN`, `BOARD_BLUEPRINT`).
 *
 * Enforces full preflight validation (P0-3, P0-5, P1-3) on the final merged JSON:
 * - Preset: ID, category, default/sample-param compilation via [BoardPresetCompiler], full-tree
 *   [BoardModules.BUILTIN] `validateNode` across `template` and `dockFallback`, v2 map structural checks;
 * - Skin: [BoardSkinResolver.validateSkin] and 4-mode resolution;
 * - Blueprint: [BoardOp.parseList], simulated [BoardSnapshot.apply], component & map validation;
 * - Unconditional Q10 script scan via [BoardPackCodec.inspectAgainst] on a single-item [BoardPackEnvelope];
 *   scripted specs are forced to [RiskLevel.HIGH], `requiresEnhancedConfirm = true`, full script source +
 *   SHA-256 digest in diffSummary, and [Q10_SCRIPT_REVIEW_PATH] marker so batch approve / auto-rebase holds them.
 */
class BoardAssetAdapter(
    private val boardAssetPort: () -> BoardAssetManagementPort?,
) : ManagementDomainAdapter {
    override val domain: ManagementDomain = ManagementDomain.BOARD_ASSET

    private val strictJson = Json { ignoreUnknownKeys = false; encodeDefaults = true }

    private data class ValidatedBoardAsset(
        val id: String,
        val name: String,
        val canonicalJson: String,
        val containsCustomScript: Boolean,
        val scriptPreviews: List<PackScriptPreview>,
        val scriptDigest: String?,
    )

    override suspend fun plan(ctx: PlanContext, command: ManagementCommand): PlannedMutation {
        require(command is BoardAssetCommand) { "BoardAssetAdapter only handles BoardAssetCommand" }
        val port = boardAssetPort()
            ?: reject(ProposalErrorCode.NOT_FOUND, "Board assets store is not configured")
        val catalog = port.presetRegistry.ensureLoaded()
        return when (command) {
            is BoardAssetCommand.Create -> planCreate(ctx, command, catalog, port.presetRegistry)
            is BoardAssetCommand.Patch -> planPatch(ctx, command, catalog, port.presetRegistry)
            is BoardAssetCommand.Delete -> planDelete(ctx, command)
        }
    }

    override suspend fun inverse(ctx: PlanContext, command: ManagementCommand): ManagementCommand? =
        when (command) {
            is BoardAssetCommand.Create -> {
                val id = (command.spec["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                if (id.isNullOrBlank()) null else BoardAssetCommand.Delete(command.assetKind, id)
            }
            // Patch & Delete restore exact before-bytes via host-persisted previousJson in ManagementRuntime.previewUndo.
            is BoardAssetCommand.Patch, is BoardAssetCommand.Delete -> null
            else -> rejectInvalid("Unsupported board asset command")
        }

    override fun needsRecyclePayload(command: ManagementCommand): Boolean =
        command is BoardAssetCommand.Delete || command is BoardAssetCommand.Patch

    override fun decodeCommand(json: String): ManagementCommand =
        strictJson.decodeFromString(BoardAssetCommand.serializer(), json)

    // ------------------------------------------------------------------ planning

    private suspend fun planCreate(
        ctx: PlanContext,
        cmd: BoardAssetCommand.Create,
        catalog: BoardPresetCatalog,
        registry: BoardPresetRegistry,
    ): PlannedMutation {
        val collectionId = cmd.assetKind.collectionId
        val rawId = (cmd.spec["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
            ?: rejectInvalid("spec.id is required (safe asset id, e.g. 'card.my_status')")
        if (!BoardAssetManagementPort.isSafeId(rawId)) {
            rejectInvalid("Invalid ${cmd.assetKind.wire} id '$rawId': use 1..64 chars of [a-zA-Z0-9._-], starting with letter/digit, no '..' or slashes")
        }
        val existing = ctx.read.readObjectJson(collectionId, rawId)
        if (existing != null) {
            val builtIn = existing["builtIn"]?.jsonPrimitive?.booleanOrNull == true
            if (builtIn) {
                rejectConflict("${cmd.assetKind.wire} '$rawId' is a built-in asset; choose a new user id or use Patch on '$rawId'")
            } else {
                rejectConflict("${cmd.assetKind.wire} '$rawId' already exists; use Patch to update it")
            }
        }

        val normalizedInput = JsonObject(cmd.spec + ("id" to JsonPrimitive(rawId)))
        val validated = validateAndNormalize(cmd.assetKind, normalizedInput, catalog, registry)
        val collectionToken = ctx.read.collectionToken(collectionId)
        val ref = BoardAssetCollections.objectRef(cmd.assetKind, validated.id)

        val diff = buildList {
            add(DiffLine("${cmd.assetKind.collectionId}['${validated.id}']", null, "${validated.name} (${validated.canonicalJson.length} chars)"))
            addAll(buildScriptDiffLines(validated.containsCustomScript, validated.scriptDigest, validated.scriptPreviews))
        }
        val risk = if (validated.containsCustomScript) RiskLevel.HIGH else RiskLevel.MEDIUM
        val step = BoardAssetStoreOp.Put(
            kind = cmd.assetKind,
            id = validated.id,
            json = validated.canonicalJson,
            previousJson = null,
            containsCustomScript = validated.containsCustomScript,
            scriptDigest = validated.scriptDigest,
            objectRefs = listOf(ref),
            summaryKey = "board_asset.create",
        )
        return PlannedMutation(
            readSet = ReadSet(listOf(ReadSetEntry.Collection(collectionId, collectionToken))),
            steps = listOf(step),
            diffSummary = diff,
            risk = risk,
            retention = RetentionNote(),
            cascadeTargets = emptyList(),
            requiresEnhancedConfirm = validated.containsCustomScript,
            hostAssignedIds = mapOf(cmd.assetKind.wire to validated.id),
        )
    }

    private suspend fun planPatch(
        ctx: PlanContext,
        cmd: BoardAssetCommand.Patch,
        catalog: BoardPresetCatalog,
        registry: BoardPresetRegistry,
    ): PlannedMutation {
        val collectionId = cmd.assetKind.collectionId
        val targetId = cmd.targetId.trim()
        if (!BoardAssetManagementPort.isSafeId(targetId)) {
            rejectInvalid("Invalid targetId '$targetId'")
        }
        val existing = ctx.read.readObjectJson(collectionId, targetId)
            ?: rejectNotFound("No ${cmd.assetKind.wire} with id '$targetId'")
        val existingToken = ctx.read.objectToken(collectionId, targetId)
            ?: rejectNotFound("No ${cmd.assetKind.wire} with id '$targetId'")
        val collectionToken = ctx.read.collectionToken(collectionId)
        val existingBuiltIn = existing["builtIn"]?.jsonPrimitive?.booleanOrNull == true
        val existingRawJson = existing["rawJson"]?.jsonPrimitive?.contentOrNull
            ?: rejectInvalid("Existing ${cmd.assetKind.wire} '$targetId' has unreadable raw JSON")
        val existingSpec = existing["spec"] as? JsonObject
            ?: runCatching { JsonInstant.parseToJsonElement(existingRawJson).jsonObject }.getOrNull()
            ?: rejectInvalid("Existing ${cmd.assetKind.wire} '$targetId' is not a JSON object")

        val requestedNewId = cmd.newId?.trim()?.takeIf { it.isNotEmpty() }
            ?: (cmd.patch["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() && it != targetId }

        val effectiveId: String
        val isDerivedCopy: Boolean
        val isExplicitOverride: Boolean
        val previousUserJson: String?
        val readEntries = mutableListOf<ReadSetEntry>(
            ReadSetEntry.Object(BoardAssetCollections.objectRef(cmd.assetKind, targetId), existingToken),
            ReadSetEntry.Collection(collectionId, collectionToken),
        )

        if (existingBuiltIn) {
            if (cmd.overrideBuiltin) {
                if (requestedNewId != null && requestedNewId != targetId) {
                    rejectInvalid("overrideBuiltin:true cannot be combined with a different newId '$requestedNewId'")
                }
                effectiveId = targetId
                isDerivedCopy = false
                isExplicitOverride = true
                previousUserJson = null
            } else {
                val existingIds = ctx.read.snapshotIds(collectionId).toSet()
                effectiveId = requestedNewId ?: deriveUserCopyId(targetId, existingIds)
                if (!BoardAssetManagementPort.isSafeId(effectiveId)) {
                    rejectInvalid("Invalid derived id '$effectiveId'")
                }
                if (effectiveId in existingIds) {
                    rejectConflict("${cmd.assetKind.wire} '$effectiveId' already exists; choose a different newId or Patch '$effectiveId' directly")
                }
                isDerivedCopy = true
                isExplicitOverride = false
                previousUserJson = null
            }
        } else {
            if (requestedNewId != null && requestedNewId != targetId) {
                if (cmd.newId.isNullOrBlank()) {
                    rejectInvalid("Cannot change id inside Patch body (got '$requestedNewId' for '$targetId'); pass params.newId to save a copy or use Create")
                }
                if (!BoardAssetManagementPort.isSafeId(requestedNewId)) {
                    rejectInvalid("Invalid newId '$requestedNewId'")
                }
                if (ctx.read.readObjectJson(collectionId, requestedNewId) != null) {
                    rejectConflict("${cmd.assetKind.wire} '$requestedNewId' already exists")
                }
                effectiveId = requestedNewId
                isDerivedCopy = true
                isExplicitOverride = false
                previousUserJson = null
            } else {
                effectiveId = targetId
                isDerivedCopy = false
                isExplicitOverride = false
                previousUserJson = existingRawJson
            }
        }

        val mergedBase = if (cmd.replace) cmd.patch else existingSpec.mergePatch(cmd.patch)
        val mergedWithId = JsonObject(mergedBase + ("id" to JsonPrimitive(effectiveId)))
        val validated = validateAndNormalize(cmd.assetKind, mergedWithId, catalog, registry)

        if (!isDerivedCopy && !isExplicitOverride && validated.canonicalJson == existingRawJson) {
            rejectInvalid("Patch changes nothing for ${cmd.assetKind.wire} '$effectiveId'")
        }

        val targetRef = BoardAssetCollections.objectRef(cmd.assetKind, effectiveId)
        val diff = buildList {
            if (isDerivedCopy) {
                add(DiffLine("${cmd.assetKind.collectionId}['$effectiveId']", null, "derived from '$targetId' (${validated.name}, ${validated.canonicalJson.length} chars)"))
            } else if (isExplicitOverride) {
                add(DiffLine("${cmd.assetKind.collectionId}['$effectiveId'].origin", "builtin", "user override"))
                add(DiffLine("${cmd.assetKind.collectionId}['$effectiveId']", "<builtin ${existingRawJson.length} chars>", "${validated.name} (${validated.canonicalJson.length} chars)"))
            } else {
                addAll(topLevelJsonDiff("${cmd.assetKind.collectionId}['$effectiveId']", existingSpec, JsonInstant.parseToJsonElement(validated.canonicalJson).jsonObject))
            }
            addAll(buildScriptDiffLines(validated.containsCustomScript, validated.scriptDigest, validated.scriptPreviews))
        }.ifEmpty {
            listOf(DiffLine("${cmd.assetKind.collectionId}['$effectiveId']", "<${existingRawJson.length} chars>", "<${validated.canonicalJson.length} chars>"))
        }

        val risk = when {
            validated.containsCustomScript || isExplicitOverride -> RiskLevel.HIGH
            else -> RiskLevel.MEDIUM
        }
        val step = BoardAssetStoreOp.Put(
            kind = cmd.assetKind,
            id = effectiveId,
            json = validated.canonicalJson,
            previousJson = previousUserJson,
            containsCustomScript = validated.containsCustomScript,
            scriptDigest = validated.scriptDigest,
            objectRefs = listOf(targetRef),
            summaryKey = when {
                isDerivedCopy -> "board_asset.derive_copy"
                isExplicitOverride -> "board_asset.override_builtin"
                else -> "board_asset.patch"
            },
        )
        return PlannedMutation(
            readSet = ReadSet(readEntries),
            steps = listOf(step),
            diffSummary = diff,
            risk = risk,
            retention = if (previousUserJson != null) RetentionNote(recycleDays = 30) else RetentionNote(),
            cascadeTargets = emptyList(),
            requiresEnhancedConfirm = validated.containsCustomScript || isExplicitOverride,
            hostAssignedIds = if (isDerivedCopy) mapOf(cmd.assetKind.wire to effectiveId) else emptyMap(),
        )
    }

    private suspend fun planDelete(
        ctx: PlanContext,
        cmd: BoardAssetCommand.Delete,
    ): PlannedMutation {
        val collectionId = cmd.assetKind.collectionId
        val targetId = cmd.targetId.trim()
        if (!BoardAssetManagementPort.isSafeId(targetId)) {
            rejectInvalid("Invalid targetId '$targetId'")
        }
        val existing = ctx.read.readObjectJson(collectionId, targetId)
            ?: rejectNotFound("No ${cmd.assetKind.wire} with id '$targetId'")
        val existingToken = ctx.read.objectToken(collectionId, targetId)
            ?: rejectNotFound("No ${cmd.assetKind.wire} with id '$targetId'")
        val collectionToken = ctx.read.collectionToken(collectionId)
        val builtIn = existing["builtIn"]?.jsonPrimitive?.booleanOrNull == true
        if (builtIn) {
            rejectForbidden("Built-in ${cmd.assetKind.wire} '$targetId' is read-only and cannot be deleted")
        }
        val existingRawJson = existing["rawJson"]?.jsonPrimitive?.contentOrNull
            ?: rejectInvalid("Existing ${cmd.assetKind.wire} '$targetId' has unreadable raw JSON")
        val name = existing["name"]?.jsonPrimitive?.contentOrNull ?: targetId
        val ref = BoardAssetCollections.objectRef(cmd.assetKind, targetId)
        val step = BoardAssetStoreOp.Delete(
            kind = cmd.assetKind,
            id = targetId,
            previousJson = existingRawJson,
            objectRefs = listOf(ref),
            summaryKey = "board_asset.delete",
        )
        return PlannedMutation(
            readSet = ReadSet(
                listOf(
                    ReadSetEntry.Object(ref, existingToken),
                    ReadSetEntry.Collection(collectionId, collectionToken),
                ),
            ),
            steps = listOf(step),
            diffSummary = listOf(
                DiffLine("${cmd.assetKind.collectionId}['$targetId']", "$name (${existingRawJson.length} chars)", null),
            ),
            risk = RiskLevel.HIGH,
            retention = RetentionNote(recycleDays = 30),
            cascadeTargets = emptyList(),
            requiresEnhancedConfirm = true,
            hostAssignedIds = emptyMap(),
        )
    }

    // ------------------------------------------------------------------ Undo support (host-produced)

    /** Builds a verified Undo [PlannedMutation] from previously applied [BoardAssetStoreOp] steps. */
    suspend fun planUndo(
        appliedOps: List<BoardAssetStoreOp>,
        readSet: ReadSet,
    ): PlannedMutation {
        val port = boardAssetPort()
            ?: reject(ProposalErrorCode.NOT_FOUND, "Board assets store is not configured")
        val catalog = port.presetRegistry.ensureLoaded()
        val inverseSteps = mutableListOf<StoreOperation>()
        val diff = mutableListOf<DiffLine>()

        for (op in appliedOps.asReversed()) {
            val ref = BoardAssetCollections.objectRef(op.kind, op.id)
            when (op) {
                is BoardAssetStoreOp.Put -> {
                    val prev = op.previousJson
                    if (prev == null) {
                        // Undo create -> delete newly created user file.
                        inverseSteps += BoardAssetStoreOp.Delete(
                            kind = op.kind,
                            id = op.id,
                            previousJson = op.json,
                            objectRefs = listOf(ref),
                            summaryKey = "board_asset.undo_create",
                        )
                        diff += DiffLine("${op.kind.collectionId}['${op.id}']", "<${op.json.length} chars>", null)
                    } else {
                        // Undo update -> restore previousJson, re-scanning for Q10 scripts.
                        val prevObj = runCatching { JsonInstant.parseToJsonElement(prev).jsonObject }.getOrNull()
                            ?: rejectInvalid("Recorded before-image for '${op.id}' is not a JSON object")
                        val validated = validateAndNormalize(op.kind, prevObj, catalog, port.presetRegistry)
                        inverseSteps += BoardAssetStoreOp.Put(
                            kind = op.kind,
                            id = op.id,
                            json = prev,
                            previousJson = op.json,
                            containsCustomScript = validated.containsCustomScript,
                            scriptDigest = validated.scriptDigest,
                            objectRefs = listOf(ref),
                            summaryKey = "board_asset.undo_put",
                        )
                        diff += DiffLine("${op.kind.collectionId}['${op.id}']", "<${op.json.length} chars>", "<previous ${prev.length} chars>")
                        diff += buildScriptDiffLines(validated.containsCustomScript, validated.scriptDigest, validated.scriptPreviews)
                    }
                }
                is BoardAssetStoreOp.Delete -> {
                    // Undo delete -> restore previousJson, re-scanning for Q10 scripts.
                    val prev = op.previousJson
                    val prevObj = runCatching { JsonInstant.parseToJsonElement(prev).jsonObject }.getOrNull()
                        ?: rejectInvalid("Recorded before-image for '${op.id}' is not a JSON object")
                    val validated = validateAndNormalize(op.kind, prevObj, catalog, port.presetRegistry)
                    inverseSteps += BoardAssetStoreOp.Put(
                        kind = op.kind,
                        id = op.id,
                        json = prev,
                        previousJson = null,
                        containsCustomScript = validated.containsCustomScript,
                        scriptDigest = validated.scriptDigest,
                        objectRefs = listOf(ref),
                        summaryKey = "board_asset.undo_delete",
                    )
                    diff += DiffLine("${op.kind.collectionId}['${op.id}']", null, "<restored ${prev.length} chars>")
                    diff += buildScriptDiffLines(validated.containsCustomScript, validated.scriptDigest, validated.scriptPreviews)
                }
            }
        }

        return PlannedMutation(
            readSet = readSet,
            steps = inverseSteps,
            diffSummary = diff,
            risk = RiskLevel.HIGH,
            retention = RetentionNote(recycleDays = 30),
            cascadeTargets = inverseSteps.flatMap { it.objectRefs }.distinct(),
            requiresEnhancedConfirm = true,
            hostAssignedIds = emptyMap(),
        )
    }

    // ------------------------------------------------------------------ full preflight validation (P0-3 + P1-3)

    private fun validateAndNormalize(
        kind: BoardAssetKind,
        rawObj: JsonObject,
        catalog: BoardPresetCatalog,
        registry: BoardPresetRegistry,
    ): ValidatedBoardAsset {
        val rawText = rawObj.toString()
        try {
            BoardPackCodec.checkRawLimits(rawText, BoardAssetManagementPort.MAX_ASSET_JSON_BYTES, BoardPackCodec.MAX_PACK_DEPTH)
        } catch (e: BoardPackException) {
            rejectInvalid(e.message ?: "Board asset JSON exceeds size or nesting limit")
        }

        val codec = BoardPackCodec(registry)
        val validationCtx = BoardValidationContext(
            snapshot = BoardSnapshot(),
            availableAssets = emptySet(),
            availableIcons = catalog.availableIconIds,
            registeredComponentTypes = BoardCoreTypes.allDeclarative(BoardModules.BUILTIN),
        )

        return when (kind) {
            BoardAssetKind.PRESET -> {
                val spec = try {
                    JsonInstant.decodeFromJsonElement(BoardPresetSpec.serializer(), rawObj)
                } catch (e: Exception) {
                    rejectInvalid("Invalid BOARD_PRESET JSON: ${e.message}")
                }
                if (!BoardAssetManagementPort.isSafeId(spec.id)) {
                    rejectInvalid("Invalid preset id '${spec.id}'")
                }
                if (spec.name.isBlank()) {
                    rejectInvalid("Preset '${spec.id}' is missing a non-blank name")
                }
                if (spec.category.lowercase() !in VALID_PRESET_CATEGORIES) {
                    rejectInvalid("Preset '${spec.id}' has invalid category '${spec.category}'; expected one of ${VALID_PRESET_CATEGORIES.sorted()}")
                }
                validatePresetCompilationAndTrees(spec, validationCtx)

                val envelope = BoardPackEnvelope(
                    id = envelopeIdFor(spec.id),
                    kind = "preset",
                    name = spec.name,
                    requires = spec.requires,
                    presets = listOf(spec),
                )
                val inspect = runInspect(codec, envelope, catalog)
                val finalSpec = spec.copy(
                    security = BoardSecurityMeta(containsCustomScript = inspect.containsCustomScript),
                )
                val canonical = BoardPackCodec.EXPORT_JSON.encodeToString(BoardPresetSpec.serializer(), finalSpec)
                checkFinalSize(canonical)
                val digest = if (inspect.containsCustomScript) scriptContentDigest(canonical, inspect.scriptPreviews) else null
                ValidatedBoardAsset(
                    id = finalSpec.id,
                    name = finalSpec.name,
                    canonicalJson = canonical,
                    containsCustomScript = inspect.containsCustomScript,
                    scriptPreviews = inspect.scriptPreviews,
                    scriptDigest = digest,
                )
            }

            BoardAssetKind.SKIN -> {
                val skin = try {
                    JsonInstant.decodeFromJsonElement(BoardSkinSpec.serializer(), rawObj)
                } catch (e: Exception) {
                    rejectInvalid("Invalid BOARD_SKIN JSON: ${e.message}")
                }
                if (!BoardAssetManagementPort.isSafeId(skin.id)) {
                    rejectInvalid("Invalid skin id '${skin.id}'")
                }
                try {
                    BoardSkinResolver.validateSkin(skin)
                } catch (e: BoardPackException) {
                    rejectInvalid(e.message ?: "Invalid skin specification")
                }
                BoardThemeMode.entries.forEach { mode ->
                    BoardSkinResolver.resolve(emptyMap(), skin, mode)
                }

                val envelope = BoardPackEnvelope(
                    id = envelopeIdFor(skin.id),
                    kind = "skin",
                    name = skin.name,
                    skins = listOf(skin),
                )
                val inspect = runInspect(codec, envelope, catalog)
                val canonical = BoardPackCodec.EXPORT_JSON.encodeToString(BoardSkinSpec.serializer(), skin)
                checkFinalSize(canonical)
                ValidatedBoardAsset(
                    id = skin.id,
                    name = skin.name,
                    canonicalJson = canonical,
                    containsCustomScript = inspect.containsCustomScript,
                    scriptPreviews = inspect.scriptPreviews,
                    scriptDigest = null,
                )
            }

            BoardAssetKind.BLUEPRINT -> {
                val bp = try {
                    JsonInstant.decodeFromJsonElement(BoardBlueprintSpec.serializer(), rawObj)
                } catch (e: Exception) {
                    rejectInvalid("Invalid BOARD_BLUEPRINT JSON: ${e.message}")
                }
                if (!BoardAssetManagementPort.isSafeId(bp.id)) {
                    rejectInvalid("Invalid blueprint id '${bp.id}'")
                }
                if (bp.name.isBlank()) {
                    rejectInvalid("Blueprint '${bp.id}' is missing a non-blank name")
                }
                val parsedOps = try {
                    BoardOp.parseList(bp.ops)
                } catch (e: BoardOpException) {
                    rejectInvalid("Blueprint '${bp.id}' has invalid ops: ${e.message}")
                }
                val simulated = try {
                    BoardSnapshot().apply(parsedOps) { hash ->
                        throw BoardOpException("Blueprint references missing blob '$hash'")
                    }
                } catch (e: BoardOpException) {
                    rejectInvalid("Blueprint '${bp.id}' dry-run failed: ${e.message}")
                }
                val bpValidationCtx = validationCtx.copy(
                    snapshot = simulated.snapshot,
                    availableAssets = bp.assets.keys,
                )
                for (panel in simulated.snapshot.panels) {
                    if (panel.type != BoardPanelType.COMPONENT) continue
                    val body = simulated.newBlobs[panel.contentHash].orEmpty()
                    if (body.isNotBlank()) {
                        val tree = runCatching { JsonInstant.parseToJsonElement(body) }.getOrNull()
                            ?: rejectInvalid("Blueprint '${bp.id}' panel '${panel.id}' content is not valid JSON")
                        validateComponentTree(tree, bpValidationCtx, "blueprint '${bp.id}' panel '${panel.id}'")
                        validateV2Maps(tree, requireMap = false, label = "blueprint '${bp.id}' panel '${panel.id}'")
                    }
                    val dock = panel.dockHash?.let { simulated.newBlobs[it] }?.takeIf { it.isNotBlank() }
                    if (dock != null && (dock.trimStart().startsWith("{") || dock.trimStart().startsWith("["))) {
                        runCatching { JsonInstant.parseToJsonElement(dock) }.getOrNull()?.let { dockTree ->
                            validateComponentTree(dockTree, bpValidationCtx, "blueprint '${bp.id}' panel '${panel.id}' dock")
                        }
                    }
                }

                val envelope = BoardPackEnvelope(
                    id = envelopeIdFor(bp.id),
                    kind = "blueprint",
                    name = bp.name,
                    blueprints = listOf(bp),
                )
                val inspect = runInspect(codec, envelope, catalog)
                val canonical = BoardPackCodec.EXPORT_JSON.encodeToString(BoardBlueprintSpec.serializer(), bp)
                checkFinalSize(canonical)
                val digest = if (inspect.containsCustomScript) scriptContentDigest(canonical, inspect.scriptPreviews) else null
                ValidatedBoardAsset(
                    id = bp.id,
                    name = bp.name,
                    canonicalJson = canonical,
                    containsCustomScript = inspect.containsCustomScript,
                    scriptPreviews = inspect.scriptPreviews,
                    scriptDigest = digest,
                )
            }
        }
    }

    private fun validatePresetCompilationAndTrees(
        spec: BoardPresetSpec,
        validationCtx: BoardValidationContext,
    ) {
        spec.params.forEach { (paramName, paramSpec) ->
            if (paramSpec.type.lowercase() !in BoardPresetCompiler.VALID_PARAM_TYPES) {
                rejectInvalid("Preset '${spec.id}' param '$paramName' has unsupported type '${paramSpec.type}'")
            }
            paramSpec.pattern?.let { pat ->
                runCatching { Regex(pat) }.getOrElse {
                    rejectInvalid("Preset '${spec.id}' param '$paramName' has invalid regex pattern: ${it.message}")
                }
            }
        }
        try {
            BoardPresetCompiler.checkPresetUrls(spec)
        } catch (e: BoardPackException) {
            rejectInvalid(e.message ?: "Preset contains a forbidden file or script URL")
        }

        val sampleParams = buildSampleParams(spec)
        val locales = (listOf(Locale.ENGLISH) + spec.i18n.keys.map { Locale.forLanguageTag(it) }).distinct()
        var primaryCompiled: me.rerere.rikkihub.data.board.CompiledPreset? = null
        for (locale in locales) {
            val compiled = try {
                BoardPresetCompiler.compile(
                    source = spec,
                    rawParams = sampleParams,
                    registeredModuleIds = REGISTERED_MODULE_IDS,
                    locale = locale,
                )
            } catch (e: BoardOpException) {
                rejectInvalid("Preset '${spec.id}' failed to compile (locale=${locale.toLanguageTag()}): ${e.message}")
            }
            if (primaryCompiled == null) primaryCompiled = compiled
        }

        val compiled = requireNotNull(primaryCompiled)
        if (compiled.panelType == BoardPanelType.COMPONENT) {
            val contentTree = runCatching { JsonInstant.parseToJsonElement(compiled.content) }.getOrNull()
                ?: rejectInvalid("Preset '${spec.id}' compiled component template is not valid JSON")
            validateComponentTree(contentTree, validationCtx, "preset '${spec.id}' template")
            validateV2Maps(
                tree = contentTree,
                requireMap = spec.category.equals("map", ignoreCase = true),
                label = "preset '${spec.id}'",
            )
            compiled.dock?.takeIf { it.isNotBlank() }?.let { dockText ->
                val trimmed = dockText.trim()
                if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                    val dockTree = runCatching { JsonInstant.parseToJsonElement(trimmed) }.getOrNull()
                        ?: rejectInvalid("Preset '${spec.id}' compiled dockFallback is not valid JSON")
                    validateComponentTree(dockTree, validationCtx, "preset '${spec.id}' dockFallback")
                }
            }
        } else if (spec.category.equals("map", ignoreCase = true)) {
            rejectInvalid("Map presets must use component panelDefaults.type with a version 2 map node")
        }
    }

    /** Supplies compliant sample values for required params that have no default (P1-3). */
    private fun buildSampleParams(spec: BoardPresetSpec): JsonObject {
        val map = linkedMapOf<String, JsonElement>()
        for ((key, param) in spec.params) {
            if (!param.required || (param.default != null && param.default !is JsonNull)) continue
            map[key] = sampleValueForParam(key, param)
        }
        return JsonObject(map)
    }

    private fun sampleValueForParam(key: String, param: BoardPresetParamSpec): JsonElement {
        if (param.enum.isNotEmpty()) return param.enum.first()
        return when (param.type.lowercase()) {
            "string", "enum" -> {
                val base = "sample"
                val limited = param.maxLength?.let { base.take(it.coerceAtLeast(1)) } ?: base
                JsonPrimitive(limited)
            }
            "entityid" -> JsonPrimitive("sample_entity".take(param.maxLength?.coerceAtLeast(1) ?: 64))
            "asset" -> JsonPrimitive("asset:sample.png")
            "color" -> JsonPrimitive("#4a90e2")
            "boolean" -> JsonPrimitive(true)
            "integer" -> {
                val lo = param.min?.toLong() ?: 1L
                val hi = param.max?.toLong() ?: Long.MAX_VALUE
                JsonPrimitive(lo.coerceAtMost(hi))
            }
            "number" -> {
                val lo = param.min ?: 1.0
                val hi = param.max ?: Double.MAX_VALUE
                JsonPrimitive(lo.coerceAtMost(hi))
            }
            "array" -> if (key == "focalPoint") {
                JsonArray(listOf(JsonPrimitive(0.5), JsonPrimitive(0.5)))
            } else {
                JsonArray(emptyList())
            }
            else -> JsonPrimitive("sample")
        }
    }

    private fun validateComponentTree(
        element: JsonElement,
        ctx: BoardValidationContext,
        label: String,
    ) {
        val errors = mutableListOf<BoardDiagnostic>()
        fun walk(el: JsonElement) {
            when (el) {
                is JsonArray -> el.forEach(::walk)
                is JsonObject -> {
                    for (mod in BoardModules.BUILTIN) {
                        for (diag in mod.validateNode(el, ctx)) {
                            if (diag.severity == BoardDiagnostic.Severity.ERROR) errors += diag
                        }
                    }
                    el.values.forEach(::walk)
                }
                else -> Unit
            }
        }
        walk(element)
        if (errors.isNotEmpty()) {
            rejectInvalid("$label failed module validation: ${errors.joinToString("; ") { "${it.code}: ${it.message}" }}")
        }
    }

    private fun validateV2Maps(tree: JsonElement, requireMap: Boolean, label: String) {
        val maps = BoardMap.walkV2Maps(tree)
        if (requireMap && maps.isEmpty()) {
            rejectInvalid("$label has category='map' but contains no version 2 map node ({\"type\":\"map\",\"version\":2,\"layers\":[...]})")
        }
        for (located in maps) {
            val node = located.node
            val layers = BoardMap.layers(node)
            if (layers.isEmpty()) {
                rejectInvalid("$label map at ${located.nodePath} must define at least one layer")
            }
            if (layers.size > BoardMap.MAX_LAYERS) {
                rejectInvalid("$label map at ${located.nodePath} exceeds max ${BoardMap.MAX_LAYERS} layers")
            }
            val layerIds = mutableSetOf<String>()
            for ((idx, layer) in layers.withIndex()) {
                val layerId = layer.str("id")?.trim().orEmpty()
                if (!BoardAssetManagementPort.isSafeId(layerId) || !layerIds.add(layerId)) {
                    rejectInvalid("$label map layers[$idx] has missing, invalid, or duplicate id '$layerId'")
                }
                val gridObj = layer["grid"] as? JsonObject
                val gridType = gridObj?.str("type")?.trim()
                if (gridType != null && gridType !in VALID_GRID_TYPES) {
                    rejectInvalid("$label map layer '$layerId' has invalid grid.type '$gridType' (expected square, hex, or free)")
                }
                val grid = BoardMap.parseGrid(layer)
                if (grid.free) {
                    (layer["vectors"] as? JsonArray)?.let { vecs ->
                        BoardMap.validateVectors(vecs)?.let { err ->
                            rejectInvalid("$label map layer '$layerId' vectors invalid: $err")
                        }
                    }
                } else {
                    val raster = BoardMap.rasterize(grid, layer)
                    for ((cell, style) in raster.cells) {
                        val fill = style.str("fill") ?: continue
                        if (fill !in BoardMap.FILL_TOKENS && !BoardSafeCss.isValidValue(fill)) {
                            rejectInvalid("$label map layer '$layerId' cell [${cell.c},${cell.r}] has unsafe fill '$fill'")
                        }
                    }
                }
                (layer["fog"] as? JsonObject)?.let { fog ->
                    BoardMap.validateFog(grid, fog)?.let { err ->
                        rejectInvalid("$label map layer '$layerId' fog invalid: $err")
                    }
                }
                layer.str("bgImage")?.takeIf { it.isNotBlank() }?.let { bg ->
                    if (!bg.startsWith("asset:") && !BoardIdentifiers.isWebImage(bg)) {
                        rejectInvalid("$label map layer '$layerId' bgImage must be a board asset or HTTP(S) image URL")
                    }
                }
            }
        }
    }

    private fun envelopeIdFor(itemId: String): String =
        "pack.$itemId".take(64)

    private fun runInspect(
        codec: BoardPackCodec,
        envelope: BoardPackEnvelope,
        catalog: BoardPresetCatalog,
    ): me.rerere.rikkihub.data.board.PackInspectResult {
        val envJson = BoardPackCodec.EXPORT_JSON.encodeToString(BoardPackEnvelope.serializer(), envelope)
        return try {
            codec.inspectAgainst(envJson, catalog)
        } catch (e: BoardPackException) {
            rejectInvalid(e.message ?: "Board pack security inspection failed")
        }
    }

    private fun checkFinalSize(canonicalJson: String) {
        val bytes = canonicalJson.toByteArray(Charsets.UTF_8).size
        if (bytes > BoardAssetManagementPort.MAX_ASSET_JSON_BYTES) {
            reject(
                ProposalErrorCode.BUDGET_EXCEEDED,
                "Board asset JSON ($bytes bytes) exceeds ${BoardAssetManagementPort.MAX_ASSET_JSON_BYTES / 1024} KB limit",
            )
        }
    }

    private fun deriveUserCopyId(baseId: String, existingIds: Set<String>): String {
        val basePrefix = baseId.take(52)
        val first = "${basePrefix}_custom"
        if (first !in existingIds && BoardAssetManagementPort.isSafeId(first)) return first
        for (i in 2..999) {
            val suffix = "_custom_$i"
            val candidate = "${baseId.take(64 - suffix.length)}$suffix"
            if (candidate !in existingIds && BoardAssetManagementPort.isSafeId(candidate)) return candidate
        }
        rejectConflict("Could not allocate a unique derived id for '$baseId'; pass params.newId explicitly")
    }

    private fun topLevelJsonDiff(prefix: String, before: JsonObject, after: JsonObject): List<DiffLine> {
        val keys = (before.keys + after.keys).sorted()
        return keys.mapNotNull { key ->
            val oldVal = before[key]
            val newVal = after[key]
            if (oldVal == newVal) null
            else DiffLine(
                path = "$prefix.$key",
                before = oldVal?.let(::shortValue),
                after = newVal?.let(::shortValue),
            )
        }
    }

    private fun shortValue(el: JsonElement): String =
        el.toString().let { if (it.length > 600) it.take(600) + "…" else it }

    companion object {
        const val Q10_SCRIPT_REVIEW_PATH = "security.q10_custom_script"
        const val Q10_SCRIPT_SOURCE_PREFIX = "security.q10_script_source"

        val VALID_PRESET_CATEGORIES: Set<String> = setOf("dock", "card", "image", "map", "tray")
        private val VALID_GRID_TYPES: Set<String> = setOf("square", "hex", "free")
        private val REGISTERED_MODULE_IDS: Set<String> = BoardModules.BUILTIN.mapTo(linkedSetOf()) { it.id }

        fun scriptContentDigest(canonicalJson: String, previews: List<PackScriptPreview>): String {
            val payload = buildString {
                append(canonicalJson)
                previews.forEach { p ->
                    append("\n---\n").append(p.itemKind).append(':').append(p.itemId).append(':').append(p.title).append('\n')
                    append(p.source)
                }
            }
            return BoardAssetManagementPort.sha256(payload.toByteArray(Charsets.UTF_8))
        }

        fun buildScriptDiffLines(
            containsCustomScript: Boolean,
            scriptDigest: String?,
            previews: List<PackScriptPreview>,
        ): List<DiffLine> {
            if (!containsCustomScript) return emptyList()
            return buildList {
                add(
                    DiffLine(
                        path = Q10_SCRIPT_REVIEW_PATH,
                        before = null,
                        after = "⚠️ Contains custom script (sandboxed iframe; requires individual user review) | sha256=${scriptDigest.orEmpty()}",
                    ),
                )
                previews.forEachIndexed { idx, preview ->
                    add(
                        DiffLine(
                            path = "$Q10_SCRIPT_SOURCE_PREFIX[$idx:${preview.title}]",
                            before = null,
                            after = preview.source,
                        ),
                    )
                }
            }
        }
    }
}
