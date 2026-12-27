package me.rerere.rikkihub.data.distill

import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.model.DistillEntrySource
import me.rerere.rikkihub.data.model.defaultDistillInsertBeforeIdentifier
import me.rerere.rikkihub.data.model.newPromptTextEntry
import me.rerere.rikkihub.data.model.withEntryAdded
import me.rerere.rikkihub.data.model.withEntryUpdated
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.tavern.core.PromptRole
import kotlin.uuid.Uuid

// One order for cross-store writes and paired backup snapshots. Never acquire from a DataStore edit.
internal val distillPublicationMutex = Mutex()
internal const val DISTILL_PUBLISH = "distill_publish"

@Serializable
data class DistillPublicationPreview(
    val fingerprint: String,
    val changes: List<Change>,
) {
    @Serializable
    enum class ChangeKind {
        @SerialName("update") UPDATE,
        @SerialName("clear_content") CLEAR_CONTENT,
        @SerialName("unlink_source_removed") UNLINK_SOURCE_REMOVED,
        @SerialName("conflict_manual_edit") CONFLICT_MANUAL_EDIT,
        @SerialName("conflict_version_drift") CONFLICT_VERSION_DRIFT,
    }

    @Serializable
    enum class Resolution {
        @SerialName("keep_local_unlink") KEEP_LOCAL_UNLINK,
        @SerialName("apply_incoming") APPLY_INCOMING,
        @SerialName("keep_both") KEEP_BOTH,
    }

    @Serializable
    data class Change(
        val assistantName: String,
        val entryName: String,
        val enabled: Boolean,
        val before: String,
        val after: String?,
        val key: String = "",
        val assistantId: String = "",
        val entryId: String = "",
        val incoming: String? = null,
        val lastWritten: String? = null,
        val kind: ChangeKind = if (after == null) ChangeKind.UNLINK_SOURCE_REMOVED
        else if (before.isNotBlank() && after.isBlank()) ChangeKind.CLEAR_CONTENT
        else ChangeKind.UPDATE,
        val resolution: Resolution? = null,
        val clearsContent: Boolean = before.isNotBlank() && after != null && after.isBlank(),
    )
}

@Serializable
data class DistillPublicationConflict(
    val operationId: String,
    val styleId: String,
    val domain: String,
    val createdAt: Long,
    val items: List<Item>,
) {
    @Serializable
    data class Item(
        val assistantId: String,
        val assistantName: String,
        val entryId: String,
        val entryName: String,
        val currentContent: String?,
        val currentFollowing: Boolean,
        val plannedBefore: String,
        val plannedAfter: String?,
        val resolution: DistillPublicationPreview.Resolution? = null,
    )
}

class DistillPublicationRequired(val preview: DistillPublicationPreview) :
    IllegalStateException("Review linked assistant changes")

internal class DistillPublicationAborted(message: String) : IllegalStateException(message)

@Serializable
internal data class DistillPublication(
    val styleId: String,
    val operationId: String,
    val domain: String,
    val previousVersion: String?,
    val previousBlocks: Map<String, String>,
    val nextVersion: String?,
    val nextBlocks: Map<String, String>,
    val versionId: String? = null,
    val versionName: String = "",
    val selectedIds: List<String>? = null,
    val snapshot: DistillVersionSnapshot? = null,
    val consumedOperationId: String? = null,
    val changes: List<EntryChange> = emptyList(),
) {
    val operationKey: String get() = "$domain:$operationId"
    val pendingKey: String get() = "$DISTILL_PUBLISH:$operationKey"

    @Serializable
    data class EntryChange(
        val assistantId: String,
        val entryId: String,
        val source: DistillEntrySource,
        val preview: DistillPublicationPreview.Change,
        val versionId: String?,
        val resolution: DistillPublicationPreview.Resolution? = null,
        val copyEntryId: String? = null,
    ) {
        val changeKey: String get() = "$assistantId:$entryId"

        val updatedSource: DistillEntrySource
            get() = when {
                resolution == DistillPublicationPreview.Resolution.KEEP_BOTH -> source.copy(followFinalized = false)
                preview.after == null -> source.copy(followFinalized = false)
                else -> source.copy(
                    styleVersionId = versionId,
                    lastWrittenContent = preview.after,
                    lastWrittenDigest = DistillEntityCodec.sha256Hex(preview.after),
                )
            }

        val copySource: DistillEntrySource?
            get() {
                if (resolution != DistillPublicationPreview.Resolution.KEEP_BOTH) return null
                val text = preview.incoming ?: return null
                return DistillEntrySource(
                    styleId = source.styleId,
                    blockId = source.blockId,
                    styleVersionId = versionId,
                    lastWrittenContent = text,
                    lastWrittenDigest = DistillEntityCodec.sha256Hex(text),
                    literalText = source.literalText,
                    followFinalized = true,
                )
            }
    }

    suspend fun planChanges(
        settings: Settings,
        resolutions: Map<String, DistillPublicationPreview.Resolution> = emptyMap(),
        load: suspend (String) -> DistillVersionSnapshot,
    ): DistillPublication {
        val versions = mutableMapOf<String, DistillVersionSnapshot>()
        val planned = buildList {
            for (assistant in settings.assistants) {
                val assistantId = assistant.id.toString()
                for ((entryId, source) in assistant.distillEntrySources) {
                    if (!source.followFinalized || source.styleId != styleId) continue
                    val blockId = source.blockId ?: continue
                    if (selectedIds != null && blockId !in selectedIds) continue
                    val entry = assistant.promptPreset.prompts.singleOrNull { it.identifier == entryId } ?: continue
                    val content = entry.content.orEmpty()
                    val previous = previousBlocks[blockId] ?: previousVersion
                    val next = nextBlocks[blockId] ?: nextVersion.takeIf { nextBlocks.isEmpty() }
                    if (next != null && next == previous && source.styleVersionId == previous) continue
                    val frozen = when (next) {
                        null -> null
                        versionId -> snapshot
                        else -> versions.getOrPut(next) { load(next) }
                    }
                    val block = frozen?.blocks?.firstOrNull { it.id == blockId }
                    val incoming = if (frozen == null || block == null) null
                    else frozen.renderedBlockTexts[blockId] ?: if (block.content.isBlank()) ""
                    else DistillFormatRenderer.renderBlock(
                        input = block.toFormatInput(),
                        baseFormat = frozen.outputFormat ?: frozen.templateSnapshot?.outputFormat ?: DistillOutputFormat(),
                        displayIndex = frozen.blocks.indexOf(block) + 1,
                    )
                    val manuallyEdited = DistillMergePlanner.isManuallyEdited(content, source)
                    val versionDrifted = source.styleVersionId != previous
                    val key = "$assistantId:$entryId"
                    val isConflict = incoming != null && (manuallyEdited || versionDrifted)
                    val chosen = if (isConflict) {
                        resolutions[key] ?: DistillPublicationPreview.Resolution.KEEP_LOCAL_UNLINK
                    } else null
                    val after = when {
                        incoming == null -> null
                        !isConflict -> incoming
                        chosen == DistillPublicationPreview.Resolution.APPLY_INCOMING -> incoming
                        else -> null
                    }
                    val kind = when {
                        incoming == null -> DistillPublicationPreview.ChangeKind.UNLINK_SOURCE_REMOVED
                        manuallyEdited -> DistillPublicationPreview.ChangeKind.CONFLICT_MANUAL_EDIT
                        versionDrifted -> DistillPublicationPreview.ChangeKind.CONFLICT_VERSION_DRIFT
                        content.isNotBlank() && incoming.isBlank() -> DistillPublicationPreview.ChangeKind.CLEAR_CONTENT
                        else -> DistillPublicationPreview.ChangeKind.UPDATE
                    }
                    val clearsContent = content.isNotBlank() && after != null && after.isBlank()
                    val copyEntryId = if (chosen == DistillPublicationPreview.Resolution.KEEP_BOTH) {
                        Uuid.random().toString()
                    } else null
                    add(
                        EntryChange(
                            assistantId = assistantId,
                            entryId = entryId,
                            source = source,
                            preview = DistillPublicationPreview.Change(
                                assistantName = assistant.name,
                                entryName = entry.name ?: entryId,
                                enabled = assistant.promptPreset.layout().entries
                                    .firstOrNull { it.identifier == entryId }?.enabled ?: entry.enabled,
                                before = content,
                                after = after,
                                key = key,
                                assistantId = assistantId,
                                entryId = entryId,
                                incoming = incoming,
                                lastWritten = if (manuallyEdited) source.lastWrittenContent else null,
                                kind = kind,
                                resolution = chosen,
                                clearsContent = clearsContent,
                            ),
                            versionId = next,
                            resolution = chosen,
                            copyEntryId = copyEntryId,
                        )
                    )
                }
            }
        }
        return copy(changes = planned)
    }

    fun preview(): DistillPublicationPreview {
        // Hash the reviewed base facts (style/block targets + each affected entry's live baseline and
        // incoming text), excluding preallocated random IDs and per-entry user resolutions so picking a
        // conflict resolution in the review dialog commits in one step when facts haven't changed.
        val comparable = copy(
            versionId = null,
            operationId = "",
            nextVersion = if (versionId != null) nextVersion?.takeUnless { it == versionId } else nextVersion,
            nextBlocks = if (versionId != null) nextBlocks.mapValues { (_, id) -> if (id == versionId) "" else id } else nextBlocks,
            changes = changes.map {
                it.copy(
                    versionId = if (versionId != null) it.versionId?.takeUnless { id -> id == versionId } else it.versionId,
                    resolution = null,
                    copyEntryId = null,
                    preview = it.preview.copy(after = null, resolution = null, clearsContent = false),
                )
            },
        )
        return DistillPublicationPreview(
            DistillEntityCodec.sha256Hex(JsonInstant.encodeToString(comparable)),
            changes.map { it.preview },
        )
    }

    fun commitFingerprint(): String {
        val comparable = copy(
            versionId = null,
            operationId = "",
            nextVersion = if (versionId != null) nextVersion?.takeUnless { it == versionId } else nextVersion,
            nextBlocks = if (versionId != null) nextBlocks.mapValues { (_, id) -> if (id == versionId) "" else id } else nextBlocks,
            changes = changes.map {
                it.copy(
                    versionId = if (versionId != null) it.versionId?.takeUnless { id -> id == versionId } else it.versionId,
                    copyEntryId = it.copyEntryId?.let { "" },
                )
            },
        )
        return DistillEntityCodec.sha256Hex(JsonInstant.encodeToString(comparable))
    }

    fun apply(settings: Settings): Settings {
        val byAssistant = changes.groupBy { it.assistantId }
        var applied = 0
        val updated = settings.assistants.map { assistant ->
            val entries = byAssistant[assistant.id.toString()] ?: return@map assistant
            val sources = assistant.distillEntrySources.toMutableMap()
            var preset = assistant.promptPreset
            for (change in entries) {
                val entry = preset.prompts.singleOrNull { it.identifier == change.entryId }
                if (entry == null || entry.content.orEmpty() != change.preview.before || sources[change.entryId] != change.source) {
                    throw DistillPublicationAborted("Linked assistant changed")
                }
                if (change.resolution == DistillPublicationPreview.Resolution.KEEP_BOTH) {
                    val newId = checkNotNull(change.copyEntryId)
                    val newSource = checkNotNull(change.copySource)
                    val incomingText = checkNotNull(change.preview.incoming)
                    if (preset.prompts.any { it.identifier == newId }) {
                        throw DistillPublicationAborted("Copy entry ID occupied")
                    }
                    val layoutEntries = preset.layout().entries
                    val origIdx = layoutEntries.indexOfFirst { it.identifier == change.entryId }
                    val beforeId = if (origIdx >= 0) {
                        layoutEntries.getOrNull(origIdx + 1)?.identifier
                            ?: assistant.defaultDistillInsertBeforeIdentifier()
                    } else {
                        assistant.defaultDistillInsertBeforeIdentifier()
                    }
                    val baseName = entry.name?.takeIf { it.isNotBlank() } ?: change.entryId
                    val newEntry = newPromptTextEntry(
                        name = "$baseName (2)",
                        content = incomingText,
                        identifier = newId,
                        enabled = change.preview.enabled,
                    ).copy(
                        role = entry.role ?: PromptRole.SYSTEM,
                        injectionPosition = entry.injectionPosition,
                        injectionDepth = entry.injectionDepth,
                        injectionOrder = entry.injectionOrder,
                        injectionTrigger = entry.injectionTrigger,
                    )
                    preset = preset.withEntryAdded(newEntry, beforeIdentifier = beforeId)
                    sources[change.entryId] = change.updatedSource
                    sources[newId] = newSource
                } else {
                    change.preview.after?.let { text ->
                        preset = preset.withEntryUpdated(change.entryId) { it.copy(content = text) }
                    }
                    sources[change.entryId] = change.updatedSource
                }
                applied++
            }
            assistant.copy(promptPreset = preset, distillEntrySources = sources)
        }
        if (applied != changes.size) {
            throw DistillPublicationAborted("Linked assistant removed")
        }
        return settings.copy(assistants = updated)
    }
}
