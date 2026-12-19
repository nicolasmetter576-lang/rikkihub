package me.rerere.rikkihub.data.model

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonIgnoreUnknownKeys
import me.rerere.rikkihub.data.board.BoardSettings
import me.rerere.rikkihub.data.creator.definition.CreatorAssistantDefinition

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
    val activeWake: Boolean = false,
    val peerMessaging: Boolean = false,
    val allowRedispatch: Boolean = false,
    val companionSubagents: Boolean = false,
    val autoContinue: Boolean = false,
    val stewardCliEffort: String? = null,
)

fun Conversation.resolveCollaboration(assistant: Assistant, boardSettings: BoardSettings?): CollaborationConfig {
    if (CreatorAssistantDefinition.isCreator(assistantId) || CreatorAssistantDefinition.isCreator(assistant.id)) {
        return CollaborationConfig(mainAware = false, autoFollow = false, enabledSpecialistIds = emptySet())
    }
    return collaborationOverride ?: assistant.collaboration ?: boardSettings?.let {
        CollaborationConfig(
            mode = CollaborationMode.TRINE,
            stewardModelId = it.stewardModelId,
            stewardCliEffort = it.stewardCliEffort,
            mainAware = it.mainAware,
            instructions = it.instructions,
        )
    } ?: CollaborationConfig()
}

internal fun Conversation.companionVisible(assistant: Assistant, boardSettings: BoardSettings?): Boolean {
    val resolved = resolveCollaboration(assistant, boardSettings)
    return resolved.mainAware && (resolved.mode != CollaborationMode.SOLO ||
        (collaborationOverride == null && assistant.collaboration == null))
}
