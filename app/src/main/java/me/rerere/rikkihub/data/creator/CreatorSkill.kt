package me.rerere.rikkihub.data.creator

import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.management.common.DiffLine

data class CreatorSkillRequest(
    val sessionId: String,
    val runId: String,
    val assistantId: String,
    val targetId: String,
    val modelId: String,
    val prompt: String,
    val quote: String,
    val previous: String,
    val checkActive: () -> Unit,
    val publish: suspend (List<String>) -> Unit,
    val proposalIds: Set<String> = emptySet(),
    val cliEffort: String? = null,
)

@Serializable
data class CreatorSkillState(
    val enabled: Boolean = true,
    val legacyVisible: Boolean = false,
    val revision: Long = 0,
    val records: List<CreatorSkillRecord> = emptyList(),
)

@Serializable
data class CreatorSkillRecord(
    val id: String,
    val assistantId: String,
    val conversationId: String,
    val branch: String,
    val targetId: String,
    val modelId: String,
    val prompt: String,
    val quote: String,
    val updatedAt: Long,
    val revision: Long,
    val status: String, // draft, running, permission, review, answered, stopped, error, finished, recovery
    val progress: String = "",
    val permission: String = "",
    val reply: String = "",
    val error: String = "",
    val canRestore: Boolean = false,
    val proposals: List<CreatorSkillProposal> = emptyList(),
    val cliEffort: String? = null,
)

@Serializable
data class CreatorSkillProposal(
    val id: String,
    val digest: String,
    val status: String, // lower-case ProposalStatus
    val title: String,
    val risk: String,
    val count: Int,
    val expiresAt: Long,
    val diff: List<DiffLine>,
    val canApply: Boolean,
    val reason: String = "",
    val undoOf: String? = null,
)

@Serializable
data class CreatorSkillAction(
    // enable, disable, save, send, stop, allow, deny, approve, reject, cancel, undo, restore, delete, refresh
    val action: String,
    // Caller generates a UUID for a new draft. revision is the last seen record revision, 0 for new.
    val id: String = "",
    val revision: Long = 0,
    // For save and send only. branch encodes generation + source message node and candidate.
    val assistantId: String = "",
    val conversationId: String = "",
    val branch: String = "",
    val targetId: String = "",
    val modelId: String = "",
    val prompt: String = "",
    val quote: String = "",
    // For approve, reject, cancel and undo: proposalId -> digest.
    val selected: Map<String, String> = emptyMap(),
    val cliEffort: String? = null,
)
