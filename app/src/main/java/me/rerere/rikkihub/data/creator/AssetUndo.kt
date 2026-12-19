package me.rerere.rikkihub.data.creator

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPreset
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPresets
import me.rerere.rikkihub.data.character.CardPatch
import me.rerere.rikkihub.data.management.adapters.board.BoardAssetAdapter
import me.rerere.rikkihub.data.management.adapters.subagent.SubagentCollections
import me.rerere.rikkihub.data.management.adapters.subagent.SubagentPresetCommand
import me.rerere.rikkihub.data.management.adapters.subagent.SubagentPresetPatch
import me.rerere.rikkihub.data.management.adapters.subagent.SubagentPresetStoreOp
import me.rerere.rikkihub.data.management.adapters.subagent.SubagentReadModel
import me.rerere.rikkihub.data.management.adapters.subagent.toPresetPatch
import me.rerere.rikkihub.data.management.common.ManagementDomain
import me.rerere.rikkihub.data.management.common.ReadSet
import me.rerere.rikkihub.data.management.common.ReadSetEntry
import me.rerere.rikkihub.data.management.ports.BoardAssetCollections
import me.rerere.rikkihub.data.management.ports.BoardAssetKind
import me.rerere.rikkihub.data.management.ports.BoardAssetStoreOp
import me.rerere.rikkihub.data.management.ports.CharacterStoreOp
import me.rerere.rikkihub.data.management.ports.StoreOperationCodec
import me.rerere.rikkihub.data.management.proposal.Proposal
import me.rerere.rikkihub.data.management.proposal.ProposalStatus
import me.rerere.rikkihub.data.management.proposal.Provenance
import me.rerere.rikkihub.data.management.runtime.ManagementRuntime
import me.rerere.rikkihub.data.model.CharacterLocalSettings
import me.rerere.rikkihub.data.model.CharacterRecord
import me.rerere.rikkihub.data.repository.CharacterRepository
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.tavern.card.CharacterCard
import java.io.File
import kotlin.uuid.Uuid

@Serializable
internal data class AssetUndo private constructor(
    private val sessionId: String,
    private val change: Change,
) {
    @Serializable
    sealed interface Change {
        @Serializable
        data class Card(
            val id: Uuid,
            val created: JsonObject? = null,
            val fields: ConfigurationDelta? = null,
        ) : Change

        @Serializable
        data class Board(
            val kind: BoardAssetKind,
            val id: String,
            val created: JsonObject? = null,
            val fields: ConfigurationDelta? = null,
            val deleted: String? = null,
        ) : Change

        @Serializable
        data class Preset(
            val inverse: SubagentPresetCommand,
            val created: WorkspaceSubagentPreset? = null,
            val workspaceIds: Set<String> = emptySet(),
            val fields: ConfigurationDelta? = null,
        ) : Change
    }

    companion object {
        suspend fun capture(
            context: Context,
            runtime: ManagementRuntime,
            characters: CharacterRepository,
            proposal: Proposal,
            folder: File,
        ): AssetUndo {
            val change = when (val op = StoreOperationCodec.decode(proposal.steps.single().opJson)) {
                is CharacterStoreOp.Create -> Change.Card(
                    Uuid.parse(op.characterId),
                    created = cardFields(
                        CardPatch.apply(CharacterCard.blank(""), op.fields),
                        CharacterLocalSettings(extraBookIds = op.extraBookIds.map(Uuid::parse).distinct()),
                    ),
                )
                is CharacterStoreOp.Patch -> {
                    val id = Uuid.parse(op.characterId)
                    val original = checkNotNull(characters.get(id))
                    check(original.revision == op.expectedRevision) { "The character was changed elsewhere" }
                    val next = original.local.copy(
                        embeddedBookId = if (op.detachCardBook) null else original.local.embeddedBookId,
                        extraBookIds = op.extraBookIds?.map(Uuid::parse)?.distinct() ?: original.local.extraBookIds,
                    )
                    Change.Card(id, fields = ConfigurationDelta.between(
                        cardFields(original.card, original.local),
                        cardFields(CardPatch.apply(original.card, op.fields), next),
                    ))
                }
                is BoardAssetStoreOp.Put -> {
                    val after = JsonInstant.parseToJsonElement(op.json).jsonObject
                    if (op.previousJson == null) Change.Board(op.kind, op.id, created = after)
                    else Change.Board(op.kind, op.id, fields = ConfigurationDelta.between(
                        JsonInstant.parseToJsonElement(op.previousJson), after,
                    ))
                }
                is BoardAssetStoreOp.Delete -> Change.Board(op.kind, op.id, deleted = op.previousJson)
                is SubagentPresetStoreOp -> capturePreset(runtime, proposal, op)
                else -> error("Unsupported configuration asset")
            }
            return AssetUndo(proposal.sessionId, change)
        }

        // Keep absent containers separate from their children. Adding one depth setting must not
        // turn an unrelated extension added after this edit into part of the undo.
        private fun cardFields(card: CharacterCard, local: CharacterLocalSettings) = buildJsonObject {
            put("data", JsonObject(card.data - "extensions"))
            val raw = card.data["extensions"]
            if (raw != null && raw !is JsonObject) put("rawExtensions", raw)
            put("hasExtensions", raw != null)
            put("extensions", JsonObject(card.extensions - "depth_prompt"))
            put("hasDepth", "depth_prompt" in card.extensions)
            put("depth", card.extensions["depth_prompt"] ?: JsonObject(emptyMap()))
            put("extraBookIds", JsonArray(local.extraBookIds.map { JsonPrimitive(it.toString()) }))
            local.embeddedBookId?.let { put("embeddedBookId", it.toString()) }
        }

        private suspend fun capturePreset(
            runtime: ManagementRuntime,
            proposal: Proposal,
            op: SubagentPresetStoreOp,
        ): Change.Preset {
            // The planner captured the inverse from the same snapshot as the forward operation.
            // Copy it into the reply's private record before the temporary payload can expire.
            val raw = checkNotNull(runtime.store.load(proposal.proposalId))
            val image = JsonInstant.parseToJsonElement(raw.decodeToString()).jsonObject
            check(image.getValue("proposalId").jsonPrimitive.content == proposal.proposalId &&
                image.getValue("digest").jsonPrimitive.content == proposal.canonicalDigest)
            val inverse = JsonInstant.decodeFromString<SubagentPresetCommand>(image.getValue("inverse").jsonPrimitive.content)
            fun edits(before: SubagentPresetPatch, after: WorkspaceSubagentPreset) = ConfigurationDelta.between(
                JsonInstant.encodeToJsonElement(before), JsonInstant.encodeToJsonElement(after.toPresetPatch()),
            )
            fun membership(before: Collection<String>, after: Collection<String>) = ConfigurationDelta.between(
                JsonInstant.encodeToJsonElement(before.toList()), JsonInstant.encodeToJsonElement(after.toList()),
            )
            return when (inverse) {
                is SubagentPresetCommand.PatchLibraryPreset -> Change.Preset(
                    inverse.copy(patch = SubagentPresetPatch()),
                    fields = edits(inverse.patch, (op as SubagentPresetStoreOp.LibraryPatch).preset),
                )
                is SubagentPresetCommand.PatchLocalPreset -> Change.Preset(
                    inverse.copy(patch = SubagentPresetPatch()),
                    fields = edits(inverse.patch, (op as SubagentPresetStoreOp.LocalUpsert).preset),
                )
                is SubagentPresetCommand.DeleteLibraryPreset -> when (op) {
                    is SubagentPresetStoreOp.LibraryCreate -> Change.Preset(inverse, op.preset, op.workspaceIds)
                    is SubagentPresetStoreOp.LibraryRestore -> Change.Preset(inverse, op.preset, op.workspaceIds)
                    else -> error("Missing shared specialist")
                }
                is SubagentPresetCommand.DeleteLocalPreset ->
                    Change.Preset(inverse, (op as SubagentPresetStoreOp.LocalUpsert).preset)
                is SubagentPresetCommand.SetPresetScope -> {
                    val operation = op as SubagentPresetStoreOp.LibrarySetScope
                    Change.Preset(inverse.copy(workspaceIds = emptySet()), fields = membership(
                        inverse.workspaceIds, inverse.workspaceIds + operation.attachWorkspaceIds - operation.detachWorkspaceIds,
                    ))
                }
                is SubagentPresetCommand.ReorderLibrary -> Change.Preset(
                    inverse.copy(orderedPresetIds = emptyList()),
                    fields = membership(inverse.orderedPresetIds, (op as SubagentPresetStoreOp.LibraryReorder).orderedPresetIds),
                )
                is SubagentPresetCommand.ReorderLocalPresets -> Change.Preset(
                    inverse.copy(orderedPresetIds = emptyList()),
                    fields = membership(inverse.orderedPresetIds, (op as SubagentPresetStoreOp.LocalReorder).orderedPresetIds),
                )
                is SubagentPresetCommand.RestoreLocalPreset, is SubagentPresetCommand.RestoreLibraryPreset ->
                    Change.Preset(inverse)
                is SubagentPresetCommand.CreateLibraryPreset, is SubagentPresetCommand.CreateLocalPreset ->
                    error("Missing stable specialist identity")
            }
        }
    }

    suspend fun editedCreation(runtime: ManagementRuntime, characters: CharacterRepository): Boolean =
        when (val target = change) {
            is Change.Card -> target.created != null && characters.get(target.id)?.let { target.edited(it) } == true
            is Change.Board -> target.created != null && checkNotNull(runtime.boardAssetPort)
                .readItem(target.kind, target.id)?.takeUnless { it.builtIn }
                ?.let { JsonInstant.parseToJsonElement(it.rawJson) != target.created } == true
            is Change.Preset -> target.created != null && target.edited(
                SubagentReadModel(runtime.readPort, runtime.roomPort.storageEpoch()).snapshot(),
            )
        }

    private fun Change.Card.edited(current: CharacterRecord) =
        current.avatarPath.isNotEmpty() || current.sourceName.isNotEmpty() || cardFields(current.card, current.local) != created

    private fun Change.Preset.edited(snapshot: SubagentReadModel.Snapshot): Boolean {
        val expected = checkNotNull(created)
        val current = when (val undo = inverse) {
            is SubagentPresetCommand.DeleteLibraryPreset -> {
                val preset = snapshot.libraryPreset(expected.id) ?: return false
                if (snapshot.linkedWorkspaces(expected.id) != workspaceIds) return true
                preset
            }
            is SubagentPresetCommand.DeleteLocalPreset ->
                snapshot.workspacePresets[undo.workspaceId]?.find { it.id == expected.id } ?: return false
            else -> error("Missing created specialist")
        }
        return !current.sameContent(expected)
    }

    private fun WorkspaceSubagentPreset.sameContent(other: WorkspaceSubagentPreset) =
        copy(version = other.version, executionRevision = other.executionRevision, sortOrder = other.sortOrder) == other

    suspend fun restore(
        context: Context,
        runtime: ManagementRuntime,
        characters: CharacterRepository,
        folder: File,
        confirmed: Boolean,
    ): Boolean {
        val source = Provenance(sessionId, "config:undo:${Uuid.random()}", Uuid.random().toString())
        return when (val target = change) {
            is Change.Card -> target.restore(characters, confirmed)
            is Change.Board -> target.restore(runtime, source, confirmed)
            is Change.Preset -> target.restore(runtime, source, confirmed)
        }
    }

    private suspend fun Change.Card.restore(characters: CharacterRepository, confirmed: Boolean): Boolean {
        if (created != null) {
            val current = characters.get(id) ?: return true
            if (!confirmed && edited(current)) return false
            check(characters.delete(id, current.revision)) { "The character was changed elsewhere" }
        } else {
            characters.update(id) { current ->
                val restored = checkNotNull(fields).restore(cardFields(current.card, current.local), confirmed = true).jsonObject
                val data = restored.getValue("data").jsonObject.toMutableMap()
                val extensions = restored.getValue("extensions").jsonObject.toMutableMap()
                val depth = restored.getValue("depth")
                if (depth !is JsonObject || depth.isNotEmpty() || restored.getValue("hasDepth").jsonPrimitive.boolean) {
                    extensions["depth_prompt"] = depth
                }
                if (extensions.isNotEmpty()) data["extensions"] = JsonObject(extensions)
                else if (restored.getValue("hasExtensions").jsonPrimitive.boolean) {
                    data["extensions"] = restored["rawExtensions"] ?: JsonObject(emptyMap())
                }
                current.copy(
                    card = CharacterCard(current.card.spec, current.card.specVersion, JsonObject(data), current.card.extra),
                    local = CharacterLocalSettings.fromJson(restored),
                )
            }
        }
        return true
    }

    private suspend fun Change.Board.restore(runtime: ManagementRuntime, source: Provenance, confirmed: Boolean): Boolean {
        val port = checkNotNull(runtime.boardAssetPort)
        val token = port.collectionToken(kind.collectionId)
        val current = port.readItem(kind, id)?.takeUnless { it.builtIn }
        val ref = BoardAssetCollections.objectRef(kind, id)
        val operation = if (deleted != null) {
            if (current?.rawJson == deleted) return true
            check(current == null) { "Another board asset now uses this ID" }
            BoardAssetStoreOp.Delete(kind, id, deleted, listOf(ref))
        } else {
            if (current == null && created != null) return true
            val latest = checkNotNull(current) { "The board asset was deleted" }
            val json = JsonInstant.parseToJsonElement(latest.rawJson)
            if (!confirmed && created != null && created != json) return false
            val previous = fields?.restore(json, confirmed = true)
            if (previous == json) return true
            BoardAssetStoreOp.Put(kind, id, latest.rawJson, previous?.toString(), objectRefs = listOf(ref))
        }
        val readSet = ReadSet(buildList {
            add(ReadSetEntry.Collection(kind.collectionId, token))
            if (current != null) add(ReadSetEntry.Object(ref, current.token))
        })
        val adapter = runtime.adapter(ManagementDomain.BOARD_ASSET) as BoardAssetAdapter
        val plan = adapter.planUndo(listOf(operation), readSet)
        val undo = runtime.proposals.previewPlan(ManagementDomain.BOARD_ASSET, "{}", plan, source)
        val result = runtime.applyConfiguration(undo)
        check(result.status == ProposalStatus.APPLIED) { result.statusReason ?: result.status.name }
        return true
    }

    private suspend fun Change.Preset.restore(runtime: ManagementRuntime, source: Provenance, confirmed: Boolean): Boolean {
        val snapshot = SubagentReadModel(runtime.readPort, runtime.roomPort.storageEpoch()).snapshot()
        fun local(workspaceId: String, id: String) = snapshot.workspacePresets[workspaceId]?.find { it.id == id }
        if (!confirmed && created != null && edited(snapshot)) return false
        fun patch(current: WorkspaceSubagentPreset): SubagentPresetPatch? {
            val latest = current.toPresetPatch()
            val restored = checkNotNull(fields).restore(JsonInstant.encodeToJsonElement(latest), confirmed = true)
            return JsonInstant.decodeFromJsonElement<SubagentPresetPatch>(restored).takeUnless { it == latest }
        }
        fun ids(current: Collection<String>): List<String> {
            val restored = checkNotNull(fields).restore(JsonInstant.encodeToJsonElement(current.toList()), confirmed = true)
            return JsonInstant.decodeFromJsonElement(restored)
        }
        val command = when (val undo = inverse) {
            is SubagentPresetCommand.DeleteLibraryPreset -> {
                if (snapshot.libraryPreset(undo.presetId) == null) return true
                undo
            }
            is SubagentPresetCommand.DeleteLocalPreset -> {
                if (local(undo.workspaceId, undo.presetId) == null) return true
                undo
            }
            is SubagentPresetCommand.PatchLibraryPreset ->
                undo.copy(patch = patch(checkNotNull(snapshot.libraryPreset(undo.presetId))) ?: return true)
            is SubagentPresetCommand.PatchLocalPreset ->
                undo.copy(patch = patch(checkNotNull(local(undo.workspaceId, undo.presetId))) ?: return true)
            is SubagentPresetCommand.SetPresetScope -> {
                val now = snapshot.linkedWorkspaces(undo.presetId)
                val next = ids(now).intersect(snapshot.knownWorkspaceIds)
                if (next == now) return true
                undo.copy(workspaceIds = next)
            }
            is SubagentPresetCommand.ReorderLibrary -> {
                val now = snapshot.libraryPresets.map { it.id }
                val next = ids(now)
                if (next == now) return true
                undo.copy(orderedPresetIds = next)
            }
            is SubagentPresetCommand.ReorderLocalPresets -> {
                val now = snapshot.workspacePresets.getValue(undo.workspaceId).sortedBy { it.sortOrder }.map { it.id }
                val next = ids(now)
                if (next == now) return true
                undo.copy(orderedPresetIds = next)
            }
            is SubagentPresetCommand.RestoreLibraryPreset -> {
                val current = snapshot.libraryPreset(undo.presetId)
                if (current != null && current.sameContent(WorkspaceSubagentPresets.parseSnapshot(undo.snapshotJson)) &&
                    snapshot.linkedWorkspaces(undo.presetId) == undo.workspaceIds.intersect(snapshot.knownWorkspaceIds)) return true
                undo
            }
            is SubagentPresetCommand.RestoreLocalPreset -> {
                val current = local(undo.workspaceId, undo.presetId)
                if (current != null && current.sameContent(WorkspaceSubagentPresets.parseSnapshot(undo.snapshotJson))) return true
                undo
            }
            is SubagentPresetCommand.CreateLibraryPreset, is SubagentPresetCommand.CreateLocalPreset ->
                error("Missing stable specialist identity")
        }
        val planned = runtime.plan(command, source)
        for (entry in planned.plan.readSet.entries.filterIsInstance<ReadSetEntry.Collection>()) {
            val token = if (entry.collectionId == SubagentCollections.LIBRARY) snapshot.libraryToken
                else snapshot.workspaceCollectionToken(entry.collectionId.removePrefix("room.workspacePresets."))
            check(token == entry.expected) { "The specialist was changed elsewhere" }
        }
        val result = runtime.applyConfiguration(runtime.freeze(planned, source))
        check(result.status == ProposalStatus.APPLIED) { result.statusReason ?: result.status.name }
        return true
    }
}
