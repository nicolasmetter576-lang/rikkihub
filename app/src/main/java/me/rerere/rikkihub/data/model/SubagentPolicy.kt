package me.rerere.rikkihub.data.model

import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.SpecialistCapability
import me.rerere.rikkihub.data.ai.tools.resolveWorkspaceToolApproval
import me.rerere.rikkihub.data.creator.definition.CreatorAssistantDefinition
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.utils.JsonInstant

@Serializable
data class GenericSubagentDefaults(
    val modelId: String? = null,
    val allowContext: Boolean = false,
    val requireApproval: Boolean = false,
    val webSearch: Boolean = true,
    val webRead: Boolean = true,
    val externalRead: Boolean = true,
    val memoryRead: Boolean = false,
    val memoryWrite: Boolean = false,
    val cliEffort: String? = null,
) {
    internal val capabilities: Set<SpecialistCapability>
        get() = buildSet {
            if (webSearch || webRead || externalRead) add(SpecialistCapability.WEB_AND_EXTERNAL)
            if (memoryRead) add(SpecialistCapability.MEMORY_READ)
            if (memoryWrite) add(SpecialistCapability.MEMORY_WRITE)
        }
}

@Serializable
data class SubagentPolicy(
    val enabled: Boolean? = null,
    val generic: Boolean? = null,
    val modes: Map<CollaborationMode, Dispatch> = emptyMap(),
    val legacyWorkspaceId: String? = null,
    val legacySoloOptOut: Boolean = false,
    val revision: Long = 0,
    val genericDefaults: GenericSubagentDefaults? = null,
    val followWorkspaceDefaults: Boolean = false,
    val genericToolEnabled: Boolean? = null,
    val specialistOverrides: Map<CollaborationMode, Boolean?> = emptyMap(),
) {
    @Serializable
    data class Dispatch(val enabled: Boolean? = null, val generic: Boolean? = null)

    fun specialistOverride(mode: CollaborationMode): Boolean? =
        if (mode in specialistOverrides) specialistOverrides[mode] else dispatch(mode).enabled

    // Before 2.105.2 a single pair of switches applied to every mode.
    fun dispatch(mode: CollaborationMode): Dispatch = modes[mode] ?: Dispatch(enabled, generic)
}

internal fun SubagentPolicy.genericDefaultsFor(workspace: WorkspaceEntity?): GenericSubagentDefaults {
    if (workspace == null || workspace.id != legacyWorkspaceId) return genericDefaults ?: GenericSubagentDefaults()
    val approvals = runCatching { JsonInstant.decodeFromString<Map<String, Boolean>>(workspace.toolApprovals) }.getOrNull()
    val requiresApproval = approvals == null ||
        resolveWorkspaceToolApproval(BuiltinToolIds.SUBAGENT, approvals, workspace.remoteEnabled)
    if (followWorkspaceDefaults || genericDefaults == null) {
        return GenericSubagentDefaults(
            modelId = workspace.subagentModelId?.takeIf { it.isNotBlank() },
            allowContext = workspace.subagentAllowContext,
            requireApproval = requiresApproval,
        )
    }
    return genericDefaults.copy(
        allowContext = genericDefaults.allowContext && workspace.subagentAllowContext,
        requireApproval = genericDefaults.requireApproval || requiresApproval,
    )
}

internal fun Conversation.dispatchMode(assistant: Assistant) =
    (collaborationOverride ?: assistant.collaboration)?.mode ?: CollaborationMode.SOLO

internal fun Conversation.legacySoloRestricted(assistant: Assistant): Boolean =
    subagents.specialistOverride(CollaborationMode.SOLO) == null &&
        assistant.subagents.specialistOverride(CollaborationMode.SOLO) == null &&
        (collaborationOverride ?: assistant.collaboration)?.mode == CollaborationMode.SOLO &&
        (if (collaborationOverride == null) assistant.subagents.legacySoloOptOut else subagents.legacySoloOptOut)

// Freeze the narrowest old grant across modes until the owner sets the independent tool.
private fun Conversation.legacyGenericEnabled(assistant: Assistant, mode: CollaborationMode): Boolean {
    val local = subagents.dispatch(mode)
    val defaults = assistant.subagents.dispatch(mode)
    val combined = mode == CollaborationMode.FUSION && assistant.subagents.legacyWorkspaceId == null
    val generic = local.generic ?: defaults.generic ?: (assistant.subagents.legacyWorkspaceId == null)
    if (mode == CollaborationMode.SOLO || mode == CollaborationMode.FUSION && !combined) {
        return generic && (local.enabled ?: defaults.enabled ?: true)
    }

    // Resolve both old switches across the conversation and assistant before merging them.
    if (mode !in subagents.modes && mode !in assistant.subagents.modes) {
        return (local.enabled ?: defaults.enabled ?: true) && generic
    }
    fun SubagentPolicy.preference(): Boolean? {
        val switches = dispatch(mode)
        if (mode !in modes && switches.enabled == false) return false
        return if (combined && mode in modes) switches.enabled else switches.generic
    }
    return subagents.preference() ?: assistant.subagents.preference() ?: (assistant.subagents.legacyWorkspaceId == null)
}

internal fun Conversation.specialistDispatch(assistant: Assistant): Boolean {
    if (CreatorAssistantDefinition.isCreator(assistantId) || CreatorAssistantDefinition.isCreator(assistant.id)) return false
    val mode = dispatchMode(assistant)
    return subagents.specialistOverride(mode) ?: assistant.subagents.specialistOverride(mode) ?:
        !legacySoloRestricted(assistant)
}

fun Conversation.allowsGenericSubagent(assistant: Assistant): Boolean {
    if (CreatorAssistantDefinition.isCreator(assistantId) || CreatorAssistantDefinition.isCreator(assistant.id)) return false
    if (dispatchMode(assistant) == CollaborationMode.TRINE) return false
    return assistant.subagents.genericToolEnabled ?: CollaborationMode.entries.all { legacyGenericEnabled(assistant, it) }
}

fun Conversation.canDispatchSubagents(assistant: Assistant): Boolean =
    dispatchMode(assistant) != CollaborationMode.TRINE && (specialistDispatch(assistant) || allowsGenericSubagent(assistant))

@Serializable
internal data class SubagentState(
    val revision: String,
    val enabled: Boolean,
    val overrideEnabled: Boolean?,
    val generic: Boolean,
    val overrideGeneric: Boolean?,
    val legacyWorkspace: Boolean,
    val defaults: GenericSubagentDefaults = GenericSubagentDefaults(),
    val specialistsEnabled: Boolean = true,
)

@Serializable
internal data class SubagentEdit(
    val revision: String,
    val action: String,
    val value: Boolean? = null,
    val defaults: GenericSubagentDefaults? = null,
)
