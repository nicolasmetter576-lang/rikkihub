package me.rerere.rikkihub.data.management.ports

import kotlinx.serialization.json.*
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPresets
import me.rerere.rikkihub.data.management.adapters.skills.SkillStoreOp
import me.rerere.rikkihub.data.management.adapters.subagent.SubagentPresetStoreOp
import me.rerere.rikkihub.data.mutation.ConversationMutationCommand

/** Closed discriminator table. No reflection/class names supplied by a peer. */
object StoreOperationCodec {
    private val json = Json { ignoreUnknownKeys = false; encodeDefaults = true }

    // The original body is part of the receipt digest. v1 never carried authority to grant access.
    internal class LegacySubagentStep(
        val operation: SubagentPresetStoreOp,
        val original: JsonObject,
    ) : StoreOperation by operation

    fun encode(op: StoreOperation): String {
        val (kind, body) = when (op) {
            is SettingsCollectionOp -> "settings.collection.v1" to json.encodeToJsonElement(SettingsCollectionOp.serializer(), op)
            is SettingsRestoreOp -> "settings.restore.v1" to json.encodeToJsonElement(SettingsRestoreOp.serializer(), op)
            is SettingsCollaborationOp -> "settings.collaboration.v1" to json.encodeToJsonElement(SettingsCollaborationOp.serializer(), op)
            is SettingsTransactionOp -> {
                val collaboration = op.operations.any {
                    json.parseToJsonElement(it).jsonObject["kind"] == JsonPrimitive("settings.collaboration.v1")
                }
                (if (collaboration) "settings.transaction.v2" else "settings.transaction.v1") to
                    json.encodeToJsonElement(SettingsTransactionOp.serializer(), op)
            }
            is SettingsFieldOp -> "settings.field.v1" to json.encodeToJsonElement(SettingsFieldOp.serializer(), op)
            is ConversationRefStripOp -> "room.strip-reference.v1" to json.encodeToJsonElement(ConversationRefStripOp.serializer(), op)
            is SkillStoreOp -> "files.skill.v1" to json.encodeToJsonElement(SkillStoreOp.serializer(), op)
            is BoardAssetStoreOp -> "files.board_asset.v1" to json.encodeToJsonElement(BoardAssetStoreOp.serializer(), op)
            is LegacySubagentStep -> "room.subagent.v1" to op.original
            is SubagentPresetStoreOp -> "room.subagent.v2" to json.encodeToJsonElement(SubagentPresetStoreOp.serializer(), op)
            is ConversationCommandOp -> {
                val kind = if (op.command is ConversationMutationCommand.SetCollaboration)
                    "room.conversation-collaboration.v1" else "room.conversation-command.v1"
                kind to json.encodeToJsonElement(ConversationCommandOp.serializer(), op)
            }
            is CharacterStoreOp -> "room.character.v1" to json.encodeToJsonElement(CharacterStoreOp.serializer(), op)
            else -> throw IllegalArgumentException("Unregistered durable operation")
        }
        return JsonObject(mapOf("kind" to JsonPrimitive(kind), "body" to body)).toString().also {
            require(it.toByteArray(Charsets.UTF_8).size <= 1024 * 1024) { "Durable step exceeds budget" }
        }
    }

    fun decode(text: String): StoreOperation {
        require(text.toByteArray(Charsets.UTF_8).size <= 1024 * 1024)
        val envelope = json.parseToJsonElement(text).jsonObject
        require(envelope.keys == setOf("kind", "body")) { "Invalid operation envelope" }
        val body = envelope.getValue("body")
        return when (val kind = envelope.getValue("kind").jsonPrimitive.content) {
            "settings.collection.v1" -> json.decodeFromJsonElement(SettingsCollectionOp.serializer(), body)
            "settings.restore.v1" -> json.decodeFromJsonElement(SettingsRestoreOp.serializer(), body)
            "settings.collaboration.v1" -> json.decodeFromJsonElement(SettingsCollaborationOp.serializer(), body)
            "settings.transaction.v1", "settings.transaction.v2" -> json.decodeFromJsonElement(SettingsTransactionOp.serializer(), body).also { transaction ->
                require(transaction.operations.size in 1..64)
                val operations = transaction.operations.map(::decode)
                require(operations.all { it is SettingsCollectionOp || it is SettingsFieldOp || it is SettingsCollaborationOp })
                require((kind == "settings.transaction.v2") == operations.any { it is SettingsCollaborationOp })
            }
            "settings.field.v1" -> json.decodeFromJsonElement(SettingsFieldOp.serializer(), body)
            "room.strip-reference.v1" -> json.decodeFromJsonElement(ConversationRefStripOp.serializer(), body)
            "files.skill.v1" -> json.decodeFromJsonElement(SkillStoreOp.serializer(), body)
            "files.board_asset.v1" -> json.decodeFromJsonElement(BoardAssetStoreOp.serializer(), body)
            "room.subagent.v1" -> {
                val original = body.jsonObject
                val record = original["preset"]?.jsonObject
                val safe = if (record == null) original else JsonObject(original + ("preset" to JsonObject(
                    record - setOf("category", "capabilities", "builtinKind", "legacyWorkspaceAccess")
                )))
                LegacySubagentStep(decodeSubagent(safe), original)
            }
            "room.subagent.v2" -> {
                body.jsonObject["preset"]?.jsonObject?.let { record ->
                    require("capabilities" in record) { "Missing specialist permissions" }
                }
                decodeSubagent(body.jsonObject)
            }
            "room.conversation-command.v1", "room.conversation-collaboration.v1" ->
                json.decodeFromJsonElement(ConversationCommandOp.serializer(), body).also {
                    require((kind == "room.conversation-collaboration.v1") ==
                        (it.command is ConversationMutationCommand.SetCollaboration))
                }
            "room.character.v1" -> json.decodeFromJsonElement(CharacterStoreOp.serializer(), body)
            else -> throw IllegalArgumentException("Unknown durable operation discriminator")
        }
    }

    private fun decodeSubagent(body: JsonObject): SubagentPresetStoreOp {
        body["preset"]?.jsonObject?.let { record ->
            require(record["id"]?.jsonPrimitive?.isString == true) { "Missing specialist identity" }
        }
        return json.decodeFromJsonElement(SubagentPresetStoreOp.serializer(), body).also { op ->
            val preset = when (op) {
                is SubagentPresetStoreOp.LibraryCreate -> op.preset
                is SubagentPresetStoreOp.LibraryPatch -> op.preset
                is SubagentPresetStoreOp.LibraryRestore -> op.preset
                is SubagentPresetStoreOp.LocalUpsert -> op.preset
                else -> return@also
            }
            require(preset.libraryPresetId == null) { "A management step cannot forge a workspace projection" }
            if (op is SubagentPresetStoreOp.LibraryCreate || op is SubagentPresetStoreOp.LocalUpsert) {
                require(preset.builtinKind == null) { "System specialists are managed by the library" }
            }
            WorkspaceSubagentPresets.validate(preset)
        }
    }
}
