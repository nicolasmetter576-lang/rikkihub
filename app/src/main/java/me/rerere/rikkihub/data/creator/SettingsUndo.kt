package me.rerere.rikkihub.data.creator

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsLedger.WorkspaceOrigin
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.management.adapters.SettingsCollectionInterpreter
import me.rerere.rikkihub.data.management.ports.SettingsCollaborationOp
import me.rerere.rikkihub.data.management.ports.SettingsCollectionOp
import me.rerere.rikkihub.data.management.ports.SettingsFieldOp
import me.rerere.rikkihub.data.management.ports.SettingsTransactionOp
import me.rerere.rikkihub.data.management.ports.StoreOperationCodec
import me.rerere.rikkihub.data.management.recovery.SettingsRecoverySnapshots

@Serializable
internal data class SettingsUndo private constructor(
    val targets: Set<String>,
    private val delta: ConfigurationDelta? = null,
    private val efforts: Map<String, String> = emptyMap(),
) {
    // The gateway has now assigned nested IDs, timestamps and normalized model settings.
    fun committed(before: Settings, after: Settings): SettingsUndo = copy(
        delta = ConfigurationDelta.between(
            SettingsRecoverySnapshots.capture(before, targets),
            SettingsRecoverySnapshots.capture(after, targets),
        ),
        efforts = buildMap {
            fun previous(slot: String, old: String?, new: String?) {
                if ("settings.defaults.slot.$slot" in targets && old != null && old != new) put(slot, old)
            }
            previous("CHAT", before.chatCliEffort, after.chatCliEffort)
            previous("FAST", before.fastCliEffort, after.fastCliEffort)
            previous("TRANSLATE", before.translateCliEffort, after.translateCliEffort)
            previous("OCR", before.ocrCliEffort, after.ocrCliEffort)
        },
    )

    fun editedCreation(current: Settings): Boolean =
        checkNotNull(delta).editedCreation(SettingsRecoverySnapshots.capture(current, targets))

    suspend fun restore(store: SettingsStore, id: String, confirmed: Boolean) {
        store.mutate(workspaceOrigin = WorkspaceOrigin.UNDO, operationId = "config:undo:$id", requestFingerprint = id) { current ->
            val snapshot = SettingsRecoverySnapshots.capture(current, targets)
            val previous = checkNotNull(delta).restore(snapshot, confirmed) as JsonObject
            val restored = SettingsRecoverySnapshots.restore(current, previous)
            SettingsCollectionInterpreter.checkRemovedModels(current, restored)
            if (efforts.isEmpty()) restored else restored.copy(
                chatCliEffort = efforts["CHAT"] ?: restored.chatCliEffort,
                fastCliEffort = efforts["FAST"] ?: restored.fastCliEffort,
                translateCliEffort = efforts["TRANSLATE"] ?: restored.translateCliEffort,
                ocrCliEffort = efforts["OCR"] ?: restored.ocrCliEffort,
            )
        }
    }

    companion object {
        fun capture(transaction: SettingsTransactionOp): SettingsUndo {
            val targets = transaction.operations.mapTo(linkedSetOf()) { encoded ->
                when (val op = StoreOperationCodec.decode(encoded)) {
                    is SettingsCollectionOp -> when {
                        op.collectionId.startsWith("settings.providers.") -> "settings.providers"
                        op.collectionId.startsWith("settings.assistants.") -> "settings.assistants"
                        op.collectionId.startsWith("settings.lorebooks.") -> "settings.lorebooks"
                        op.collectionId == "settings.tavern.regexScripts" -> "settings.tavern"
                        else -> op.collectionId
                    }
                    is SettingsFieldOp -> op.fieldId
                    is SettingsCollaborationOp -> "settings.assistants.${op.assistantId}.collaboration"
                    else -> error("Unexpected setting operation")
                }
            }
            return SettingsUndo(targets)
        }
    }
}
