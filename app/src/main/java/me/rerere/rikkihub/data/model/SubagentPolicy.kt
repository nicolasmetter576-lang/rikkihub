package me.rerere.rikkihub.data.model

import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.SpecialistCapability
import me.rerere.rikkihub.data.ai.tools.resolveWorkspaceToolApproval
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity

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

internal fun Assistant.workerSources(
    recipient: String,
    original: Set<SpecialistCapability>,
    generic: GenericSubagentDefaults? = null,
): Set<String> = buildSet {
    fun include(source: String, inherited: Boolean) {
        if (subagents.externalGrants[source]?.get(recipient) ?: inherited) add(source)
    }
    include("memory_read", SpecialistCapability.MEMORY_READ in original)
    include("memory_write", SpecialistCapability.MEMORY_WRITE in original)
    val external = SpecialistCapability.WEB_AND_EXTERNAL in original
    include("search_web", external && generic?.webSearch != false)
    include("scrape_web", external && generic?.webRead != false)
    for (server in mcpServers) include("mcp:$server", external && generic?.externalRead != false)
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
    /** Assistant-owned source, then stable recipient id. Absent entries retain the original role's choice. */
    val externalGrants: Map<String, Map<String, Boolean>> = emptyMap(),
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
    val requiresApproval = resolveWorkspaceToolApproval(BuiltinToolIds.SUBAGENT, workspace.toolApprovalOverrides(), workspace.remoteEnabled)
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
    resolveCollaboration(assistant, null).mode

internal fun Conversation.legacySoloRestricted(assistant: Assistant): Boolean =
    subagents.specialistOverride(CollaborationMode.SOLO) == null &&
        assistant.subagents.specialistOverride(CollaborationMode.SOLO) == null &&
        !automaticCollaboration(assistant) && dispatchMode(assistant) == CollaborationMode.SOLO &&
        (if (collaborationOverride.choosesMode) subagents.legacySoloOptOut else assistant.subagents.legacySoloOptOut)

private fun SubagentPolicy.legacyGenericChoice(owner: SubagentPolicy, mode: CollaborationMode): Boolean? {
    val combined = mode == CollaborationMode.FUSION && owner.legacyWorkspaceId == null
    if (mode == CollaborationMode.SOLO || mode == CollaborationMode.FUSION && !combined ||
        mode !in modes && mode !in owner.modes
    ) {
        val local = dispatch(mode)
        val defaults = owner.dispatch(mode)
        if ((local.enabled ?: defaults.enabled) == false) return false
        return local.generic ?: defaults.generic
    }
    fun SubagentPolicy.preference(): Boolean? {
        val switches = dispatch(mode)
        if (mode !in modes && switches.enabled == false) return false
        return if (combined && mode in modes) switches.enabled else switches.generic
    }
    return preference() ?: owner.preference()
}

// Preserve explicit old grants and the narrowest old restriction. An unset switch is not an opt-in.
private fun SubagentPolicy.genericPreference(chat: SubagentPolicy = SubagentPolicy()): Boolean {
    chat.genericToolEnabled?.let { return it }
    genericToolEnabled?.let { return it }
    var selected = false
    for (mode in CollaborationMode.entries) {
        when (chat.legacyGenericChoice(this, mode)) {
            true -> selected = true
            false -> return false
            null -> if (legacyWorkspaceId != null) return false
        }
    }
    return selected
}

internal fun Conversation.specialistDispatch(assistant: Assistant): Boolean {
    val mode = dispatchMode(assistant)
    return subagents.specialistOverride(mode) ?: assistant.subagents.specialistOverride(mode) ?:
        !legacySoloRestricted(assistant)
}

internal fun Assistant.newChatGenericSubagentEnabled() =
    defaultGenericSubagentEnabled ?: subagents.genericPreference()

internal fun Conversation.genericSubagentPreference(assistant: Assistant) =
    assistant.subagents.genericPreference(subagents)

fun Conversation.allowsGenericSubagent(assistant: Assistant): Boolean = when (dispatchMode(assistant)) {
    CollaborationMode.SOLO -> specialistDispatch(assistant) && genericSubagentPreference(assistant)
    CollaborationMode.FUSION -> genericSubagentPreference(assistant)
    CollaborationMode.TRINE -> false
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
    val sources: List<Source> = emptyList(),
) {
    @Serializable
    data class Source(
        val id: String,
        val name: String,
        val available: Boolean,
        val recipients: List<Recipient>,
        val tools: List<String> = emptyList(),
    )

    @Serializable
    data class Recipient(
        val id: String,
        val name: String,
        val key: String,
        val selected: Boolean,
        val override: Boolean?,
    )
}

@Serializable
internal data class SubagentEdit(
    val revision: String,
    val action: String,
    val value: Boolean? = null,
    val defaults: GenericSubagentDefaults? = null,
    val source: String? = null,
    val recipient: String? = null,
)
