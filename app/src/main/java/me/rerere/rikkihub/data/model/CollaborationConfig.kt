package me.rerere.rikkihub.data.model

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonIgnoreUnknownKeys
import me.rerere.rikkihub.data.board.BoardSettings
import me.rerere.rikkihub.data.mutation.MutationConflictException

@Serializable
enum class CollaborationMode { SOLO, FUSION, TRINE }

// Older recovery snapshots can still contain retired collaboration options.
@OptIn(ExperimentalSerializationApi::class)
@JsonIgnoreUnknownKeys
@Serializable
data class CollaborationConfig(
    val mode: CollaborationMode = CollaborationMode.SOLO,
    val fusionSpecialistId: String? = null,
    val stewardModelId: String? = null,
    val mainAware: Boolean = true,
    val autoFollow: Boolean = true,
    /** null follows the enabled library roles. An empty set explicitly selects none. */
    val enabledSpecialistIds: Set<String>? = null,
    val instructions: String = "",
    val autoWake: Boolean = true,
    val activeWake: Boolean = true,
    val peerMessaging: Boolean = true,
    val allowRedispatch: Boolean = true,
    val companionSubagents: Boolean = true,
    val autoContinue: Boolean = false,
    val stewardCliEffort: String? = null,
    // A null field set is a complete pre-upgrade configuration, including explicit empty selections.
    val overrideFields: Set<String>? = null,
) {
    internal fun over(base: CollaborationConfig): CollaborationConfig {
        val fields = overrideFields ?: return this
        return base.copy(
            mode = if ("mode" in fields) mode else base.mode,
            fusionSpecialistId = if ("fusionSpecialistId" in fields) fusionSpecialistId else base.fusionSpecialistId,
            stewardModelId = if ("stewardModelId" in fields) stewardModelId else base.stewardModelId,
            stewardCliEffort = if ("stewardCliEffort" in fields) stewardCliEffort else base.stewardCliEffort,
            autoFollow = if ("autoFollow" in fields) autoFollow else base.autoFollow,
            enabledSpecialistIds = if ("enabledSpecialistIds" in fields) enabledSpecialistIds else base.enabledSpecialistIds,
            instructions = if ("instructions" in fields) instructions else base.instructions,
            companionSubagents = if ("companionSubagents" in fields) companionSubagents else base.companionSubagents,
            allowRedispatch = if ("allowRedispatch" in fields) allowRedispatch else base.allowRedispatch,
            autoContinue = if ("autoContinue" in fields) autoContinue else base.autoContinue,
        )
    }

    internal fun changesFrom(base: CollaborationConfig): Set<String> = buildSet {
        if (mode != base.mode) add("mode")
        if (fusionSpecialistId != base.fusionSpecialistId) add("fusionSpecialistId")
        if (stewardModelId != base.stewardModelId) add("stewardModelId")
        if (stewardCliEffort != base.stewardCliEffort) add("stewardCliEffort")
        if (autoFollow != base.autoFollow) add("autoFollow")
        if (enabledSpecialistIds != base.enabledSpecialistIds) add("enabledSpecialistIds")
        if (instructions != base.instructions) add("instructions")
        if (companionSubagents != base.companionSubagents) add("companionSubagents")
        if (allowRedispatch != base.allowRedispatch) add("allowRedispatch")
        if (autoContinue != base.autoContinue) add("autoContinue")
    }

    internal fun edited(base: CollaborationConfig, previous: CollaborationConfig?, chooseMode: Boolean = false): CollaborationConfig {
        val fields = if (previous != null && previous.overrideFields == null) null else
            previous?.overrideFields.orEmpty() + changesFrom(base) + if (chooseMode) setOf("mode") else emptySet()
        return copy(overrideFields = fields)
    }

    /** Apply only the fields explicitly requested by a configuration tool. Keep existing inheritance. */
    internal fun patch(previous: CollaborationConfig?, fields: Set<String>?): CollaborationConfig {
        if (fields == null) return this
        val base = previous ?: CollaborationConfig()
        val next = copy(overrideFields = fields).over(base)
        val changed = next.edited(base, previous, chooseMode = "mode" in fields)
        val selected = changed.overrideFields ?: return changed
        return changed.copy(overrideFields = selected + fields)
    }

    internal fun executionSettings() = copy(
        instructions = "", autoFollow = true, autoContinue = false, overrideFields = null,
        activeWake = true, peerMessaging = true, autoWake = true,
        mainAware = mode != CollaborationMode.SOLO || mainAware,
    )
}

internal val CollaborationConfig?.choosesMode: Boolean
    get() = this != null && (overrideFields == null || "mode" in overrideFields)

/** Compare the fields the editor actually saw, then apply only its edits to the current stored overrides. */
internal fun CollaborationConfig?.mergeCollaborationEdit(
    original: CollaborationConfig?,
    displayed: CollaborationConfig?,
    submitted: CollaborationConfig?,
    effective: CollaborationConfig,
    chooseMode: Boolean,
): CollaborationConfig? {
    if (submitted == null || displayed == null) {
        if (this != original && this != submitted) throw MutationConflictException("Collaboration settings changed")
        return submitted
    }
    val fields = submitted.changesFrom(displayed).toMutableSet()
    if (chooseMode) fields += "mode"
    if (fields.isEmpty()) return this
    // The chosen effort belongs to the selected backend. Do not combine two incompatible snapshots.
    if ("stewardModelId" in fields || "stewardCliEffort" in fields) {
        fields += setOf("stewardModelId", "stewardCliEffort")
    }
    val concurrent = effective.changesFrom(displayed)
    val remaining = submitted.changesFrom(effective)
    if (fields.any { it in concurrent && it in remaining }) {
        throw MutationConflictException("Collaboration field changed")
    }
    return submitted.copy(overrideFields = fields).over(this ?: CollaborationConfig()).copy(
        overrideFields = if (this != null && overrideFields == null) null else this?.overrideFields.orEmpty() + fields,
    )
}

internal fun Conversation.automaticCollaboration(assistant: Assistant) =
    !collaborationOverride.choosesMode && !assistant.collaboration.choosesMode

fun Conversation.resolveCollaboration(assistant: Assistant, boardSettings: BoardSettings?): CollaborationConfig {
    val automatic = boardSettings?.let {
        CollaborationConfig(
            mode = CollaborationMode.TRINE,
            stewardModelId = it.stewardModelId,
            stewardCliEffort = it.stewardCliEffort,
            mainAware = it.mainAware,
            instructions = it.instructions,
        )
    } ?: CollaborationConfig()
    val inherited = assistant.collaboration?.over(automatic) ?: automatic
    val config = collaborationOverride?.over(inherited) ?: inherited
    val legacyBoard = boardSettings != null && automaticCollaboration(assistant)
    return config.copy(
        mainAware = !legacyBoard && config.mode != CollaborationMode.SOLO || config.mainAware,
        activeWake = true, autoWake = true, peerMessaging = true,
        companionSubagents = !legacyBoard && config.companionSubagents,
        allowRedispatch = !legacyBoard && config.allowRedispatch,
        overrideFields = null,
    )
}

internal fun Conversation.companionVisible(assistant: Assistant, boardSettings: BoardSettings?): Boolean {
    val resolved = resolveCollaboration(assistant, boardSettings)
    return resolved.mainAware && (resolved.mode != CollaborationMode.SOLO ||
        automaticCollaboration(assistant))
}
